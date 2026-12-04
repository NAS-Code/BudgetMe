package com.budgetme

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.drawText
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

// The daily loop: Today (one number first, what to do next), the Sort streak, and Insights' one-card weekly recap.

/** The Daily Budget: what's left of the monthly budgets (not the weekend ones) spread over the days left, today included. */
fun safeToday(cats: List<Category>, spentBy: Map<String, Long>, month: YearMonth, today: LocalDate): Long =
    monthlyLeft(cats, spentBy) / (month.lengthOfMonth() - today.dayOfMonth + 1)

/** What's left of the monthly budgets (not weekend ones); a category over its budget counts as 0, not less. */
fun monthlyLeft(cats: List<Category>, spentBy: Map<String, Long>) = cats.filter { !it.archived && (it.budgetCents ?: 0) > 0 && it.period != "weekend_month" }
    .sumOf { (it.budgetCents!! - (spentBy[it.id] ?: 0L)).coerceAtLeast(0) }

/** Days in a row with an empty Inbox at some point, ending today (or yesterday, while today is still open). */
fun streakDays(days: Set<String>, today: LocalDate): Int {
    var d = if (today.toString() in days) today else today.minusDays(1)
    var n = 0
    while (d.toString() in days) { n++; d = d.minusDays(1) }
    return n
}

object Streak {
    private fun days(ctx: Context): Set<String> = Brain.prefs(ctx).getStringSet("streak_days", emptySet()).orEmpty()
    /** The Inbox is empty now: today counts. */
    fun mark(ctx: Context, today: LocalDate = LocalDate.now()) {
        val all = days(ctx)
        if (today.toString() in all) return
        val keep = (all + today.toString()).filter { it >= today.minusDays(400).toString() }.toSet()
        val p = Brain.prefs(ctx)
        p.edit().putStringSet("streak_days", keep).putInt("streak_best", maxOf(p.getInt("streak_best", 0), streakDays(keep, today))).apply()
    }
    fun current(ctx: Context, today: LocalDate = LocalDate.now()) = streakDays(days(ctx), today)
    fun best(ctx: Context) = Brain.prefs(ctx).getInt("streak_best", 0)
}

private fun leftText(cents: Long) = if (cents >= 0) "${money(cents)} left" else "${money(-cents)} over"

/** What filing a purchase under c does to its budget: "Fun Wk 1: $118 → $76 left". Null without a budget. */
suspend fun budgetImpact(ctx: Context, t: Txn, c: Choice): String? {
    val cat = Brain.categories(ctx).firstOrNull { it.id == c.categoryId } ?: return null
    val budget = cat.budgetCents?.takeIf { it > 0 } ?: return null
    val dao = AppDb.get(ctx).dao()
    val (label, left) = c.week?.let { fw ->
        val w = weekStatuses(YearMonth.parse(fw.budgetMonth), budget, dao.monthList(fw.budgetMonth).filter { it.categoryId == cat.id },
            Brain.weekRollover(ctx), LocalDate.now()).firstOrNull { it.week == fw.week } ?: return null
        "${cat.name} Wk ${fw.week}" to w.budget - w.spent
    } ?: (cat.name to budget - dao.monthList(t.date.take(7)).filter { it.categoryId == cat.id }.sumOf { it.amountCents })
    return "$label: ${money(left)} → ${leftText(left - t.amountCents)}"
}

/** A 24x24 line icon from SVG path data (the mockup's icons; the core icon set has no flame or tray). */
fun lineIcon(name: String, vararg paths: String): androidx.compose.ui.graphics.vector.ImageVector =
    androidx.compose.ui.graphics.vector.ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (d in paths) addPath(androidx.compose.ui.graphics.vector.PathParser().parsePathString(d).toNodes(),
            stroke = androidx.compose.ui.graphics.SolidColor(Color.Black), strokeLineWidth = 2f,
            strokeLineCap = androidx.compose.ui.graphics.StrokeCap.Round, strokeLineJoin = androidx.compose.ui.graphics.StrokeJoin.Round)
    }.build()
val FlameIcon = lineIcon("flame", "M12 3c1 4 5 5 5 10a5 5 0 0 1-10 0c0-2 1-3 2-4 0 2 1 3 2 3 0-3-1-6 1-9z")
val TrayIcon = lineIcon("tray", "M7 5h10a3 3 0 0 1 3 3v8a3 3 0 0 1-3 3H7a3 3 0 0 1-3-3V8a3 3 0 0 1 3-3z", "M4 13h4l2 3h4l2-3h4")

@Composable
fun StreakChip(days: Int, best: Boolean = false) {
    if (days <= 0) return
    val amber = if (isDark()) Color(0xFFF0BE5A) else Color(0xFF8A5A00)
    Surface(shape = RoundedCornerShape(50), color = amber.copy(alpha = 0.16f), contentColor = amber) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(FlameIcon, null, Modifier.size(16.dp))
            Text("$days-day streak" + if (best) " · new best" else "", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** A jar filling up: fraction of the target saved. */
@Composable
fun Jar(fraction: Float, color: Color, width: Dp = 44.dp, height: Dp = 56.dp, label: String? = null) {
    Box(Modifier.size(width, height).clip(RoundedCornerShape(10.dp, 10.dp, 14.dp, 14.dp))
        .border(2.dp, color, RoundedCornerShape(10.dp, 10.dp, 14.dp, 14.dp)), contentAlignment = Alignment.BottomCenter) {
        Box(Modifier.fillMaxWidth().fillMaxHeight(fraction.coerceIn(0f, 1f)).background(color.copy(alpha = 0.45f)))
        label?.let { Text(it, Modifier.align(Alignment.Center), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
    }
}

/** Today: safe to spend, what to sort (and the streak), budgets as rings, the closest Saving-for jar. */
@Composable
fun TodayScreen(cats: List<Category>, onSort: () -> Unit, onPlan: () -> Unit, onSettings: () -> Unit) {
    val ctx = LocalContext.current
    val dao = remember { AppDb.get(ctx).dao() }
    val today = LocalDate.now(); val m = YearMonth.from(today); val ym = m.toString()
    val txns by remember(ym) { dao.month(ym) }.collectAsState(initial = emptyList())
    val inbox by remember { dao.inbox() }.collectAsState(initial = null)
    val deposits by remember { dao.deposits() }.collectAsState(initial = emptyList())
    val transfers by remember { dao.transfersToFile() }.collectAsState(initial = emptyList())
    val lines by remember(ym) { dao.lines(ym) }.collectAsState(initial = emptyList())
    val saveLines by produceState(emptyList<Line>(), lines) { value = withContext(Dispatchers.IO) { dao.saveLines() } }
    val toSort = (inbox?.size ?: 0) + deposits.size + transfers.size
    var streak by remember { mutableIntStateOf(Streak.current(ctx)) }
    LaunchedEffect(inbox) { if (inbox?.isEmpty() == true) Streak.mark(ctx); streak = Streak.current(ctx) }
    val budgeted = cats.filter { !it.archived && (it.budgetCents ?: 0) > 0 }
    val spentBy = txns.groupBy { it.categoryId }.mapValues { (_, l) -> l.sumOf { it.amountCents } }.filterKeys { it != null }.mapKeys { it.key!! }
    val rollover = Brain.weekRollover(ctx)
    val weeks = budgeted.filter { it.period == "weekend_month" }.associate { c ->
        c.id to currentWeek(weekStatuses(m, c.budgetCents!!, txns.filter { it.categoryId == c.id }, rollover, today), today)
    }
    val budgetTotal = budgeted.sumOf { it.budgetCents!! }; val spentTotal = budgeted.sumOf { spentBy[it.id] ?: 0L }
    val pace = budgetTotal * today.dayOfMonth / m.lengthOfMonth()
    val ringColors = categoryColors()

    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(today.format(DateTimeFormatter.ofPattern("EEEE, MMM d")), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(when (java.time.LocalTime.now().hour) { in 5..11 -> "Good morning"; in 12..17 -> "Good afternoon"; else -> "Good evening" },
                    style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
            }
            StreakChip(streak)
            IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings and categories") }
        }

        val heroTop = MaterialTheme.colorScheme.primaryContainer
        val heroBottom = androidx.compose.ui.graphics.lerp(heroTop, MaterialTheme.colorScheme.background, 0.45f)
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(
            containerColor = Color.Transparent, contentColor = MaterialTheme.colorScheme.onPrimaryContainer)) {
            Column(Modifier.background(androidx.compose.ui.graphics.Brush.linearGradient(listOf(heroTop, heroBottom))).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // side by side, same size: the daily number (monthly budgets) and each weekend budget, each saying where it comes from
                val daysLeft = m.lengthOfMonth() - today.dayOfMonth + 1
                val monthlyLeft = monthlyLeft(cats, spentBy)
                val weekendCats = budgeted.filter { it.period == "weekend_month" }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    Column(Modifier.weight(1f)) {
                        // both titles one line (shortened if need be), so the numbers and their explanations line up
                        Text("Daily Budget", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(money(safeToday(cats, spentBy, m, today)), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                        Text("${money(monthlyLeft)} left in your monthly budgets ÷ $daysLeft day${if (daysLeft == 1) "" else "s"}" +
                            if (weekendCats.isNotEmpty()) " (not ${weekendCats.joinToString { it.name }})" else "",
                            Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                    }
                    for (c in weekendCats) weeks[c.id]?.let { w ->
                        Column(Modifier.weight(1f)) {
                            Text("${c.name} this week", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(money(Math.abs(w.budget - w.spent)) + if (w.spent > w.budget) " over" else "",
                                style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                            Text("Left of ${money(w.budget)} for ${dayRange(w.days)}", Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (budgetTotal > 0) {
                    // the bar, with a tick where an even pace would be today
                    BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 8.dp).height(18.dp), contentAlignment = Alignment.CenterStart) {
                        LinearProgressIndicator(progress = { (spentTotal.toFloat() / budgetTotal).coerceIn(0f, 1f) },
                            Modifier.fillMaxWidth().height(10.dp), color = MaterialTheme.colorScheme.primary,
                            trackColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f), drawStopIndicator = {})
                        Box(Modifier.offset(x = maxWidth * (pace.toFloat() / budgetTotal).coerceIn(0f, 1f) - 1.dp).size(2.dp, 18.dp)
                            .background(MaterialTheme.colorScheme.onPrimaryContainer, RoundedCornerShape(1.dp)))
                    }
                    Text("Spent ${money(spentTotal)} of ${money(budgetTotal)} · " +
                        if (spentTotal <= pace) "${money(pace - spentTotal)} under an even pace" else "${money(spentTotal - pace)} over an even pace",
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        if (inbox != null) {
            if (toSort > 0) Card(Modifier.fillMaxWidth().clickable(onClick = onSort), shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.onPrimary, contentColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(42.dp)) { Box(contentAlignment = Alignment.Center) { Text("$toSort", fontWeight = FontWeight.Bold) } }
                    Column(Modifier.weight(1f)) {
                        Text("$toSort to sort", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Text("About ${maxOf(5, toSort * 6)} seconds" + if (streak > 0) " · keeps your streak" else "", style = MaterialTheme.typography.bodySmall)
                    }
                    Text("›", style = MaterialTheme.typography.headlineSmall)
                }
            } else Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Icon(Icons.Default.Check, null, tint = MaterialTheme.colorScheme.primary)
                    Text("All sorted. Nothing waiting.", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }

        if (budgeted.isNotEmpty()) Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
            Column(Modifier.padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // each ring a third of the width; a short last row is centered
                BoxWithConstraints { val third = maxWidth / 3
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (row in budgeted.chunked(3)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            for (c in row) BudgetRing(c.name, spentBy[c.id] ?: 0L, c.budgetCents!!, weeks[c.id], Modifier.width(third), onPlan,
                        ringColors[budgeted.indexOf(c) % ringColors.size])
                        }
                    }
                }
            }
        }

        // the bucket closest to its target
        Savings.buckets(ctx).map { it to savedIn(it.name, saveLines) }.filter { it.second > 0 }
            .maxByOrNull { (b, s) -> s.toFloat() / b.targetCents }?.let { (b, saved) ->
                Card(Modifier.fillMaxWidth().clickable(onClick = onPlan), shape = RoundedCornerShape(20.dp)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Jar(saved.toFloat() / b.targetCents, MaterialTheme.colorScheme.primary)
                        Column {
                            Text(if (saved >= b.targetCents) "${b.name} · fully saved" else "${b.name} · ${saved * 100 / b.targetCents}% there",
                                fontWeight = FontWeight.SemiBold)
                            Text("${money(saved)} of ${money(b.targetCents)}" + if (saved < b.targetCents) " · ${money(b.targetCents - saved)} to go" else "",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
    }
}

/**
 * Where a marker's date label goes: just under the pace ring (ringY), or just above it when the spending line runs
 * through that spot; when both are crowded, whichever is farther from the line. Kept inside minY..maxY.
 */
fun labelY(ringY: Float, labelH: Float, gap: Float, greenYs: List<Float>, minY: Float, maxY: Float): Float {
    val below = ringY + gap; val above = ringY - gap - labelH
    fun clearance(top: Float) = greenYs.minOfOrNull { y -> maxOf(top - y, y - (top + labelH), 0f) } ?: Float.MAX_VALUE
    val pick = when {
        clearance(below) >= gap / 2 -> below
        clearance(above) >= gap / 2 -> above
        clearance(below) >= clearance(above) -> below
        else -> above
    }
    return pick.coerceIn(minY, maxY - labelH)
}

/** Plan's top card: spending so far against an even pace, as a line. */
@Composable
fun PaceCard(budget: Long, spent: List<Txn>, month: YearMonth, today: LocalDate?) {
    val total = spent.sumOf { it.amountCents }
    val days = month.lengthOfMonth()
    val upTo = today?.dayOfMonth ?: days
    val pace = budget * upTo / days
    val green = MaterialTheme.colorScheme.primary; val grid = MaterialTheme.colorScheme.outlineVariant
    val paceMark = MaterialTheme.colorScheme.onSurfaceVariant
    Card(Modifier.fillMaxWidth().padding(vertical = 8.dp), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row {
                Text(if (today != null) "Spent vs even pace" else "Spent this month", Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(if (today == null) "${money(total)} of ${money(budget)}" else if (total <= pace) "${money(pace - total)} under" else "${money(total - pace)} over",
                    fontWeight = FontWeight.SemiBold, color = if (today == null || total <= pace) green else MaterialTheme.colorScheme.error)
            }
            if (budget > 0) {
                // counted toward this month but dated last month (a weekend that started on the 30th): it counts from day 1
                val byDay = spent.groupBy { t -> LocalDate.parse(t.date).let { if (YearMonth.from(it) < month) 1 else minOf(it.dayOfMonth, upTo) } }
                    .mapValues { (_, l) -> l.sumOf { it.amountCents } }
                val cum = (1..upTo).runningFold(0L) { acc, d -> acc + (byDay[d] ?: 0L) }.drop(1)
                val top = maxOf(budget, total).toFloat()
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val labelStyle = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
                val mon = month.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)
                Canvas(Modifier.fillMaxWidth().height(120.dp)) {
                    val h = size.height - 4.dp.toPx()
                    fun pt(day: Int, cents: Long) = Offset(size.width * day / days, h * (1 - cents / top))
                    // markers on the 10th and 20th: a ring on the pace line with its date, a dot where spending stood that day
                    for (d in listOf(10, 20)) {
                        val label = measurer.measure("$mon $d", labelStyle)
                        val x0 = pt(d, 0).x - label.size.width / 2f
                        // the spending line's height under the label (days the label spans), so the label can move off it
                        val span = (x0 / size.width * days).toInt()..((x0 + label.size.width) / size.width * days).toInt() + 1
                        val greenYs = span.filter { it in 1..cum.size }.map { pt(it, cum[it - 1]).y }
                        drawText(label, topLeft = Offset(x0, labelY(pt(d, budget * d / days).y, label.size.height.toFloat(), 12.dp.toPx(),
                            greenYs, 0f, size.height)))
                    }
                    drawLine(grid, pt(0, 0), pt(days, budget), strokeWidth = 4f, pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 14f)))
                    val path = Path().apply { moveTo(0f, h); cum.forEachIndexed { i, c -> pt(i + 1, c).let { lineTo(it.x, it.y) } } }
                    drawPath(path, green, style = Stroke(width = 8f))
                    // where an even pace puts you on those days: a ring on the dashed line, to compare with the dot
                    for (d in listOf(10, 20)) drawCircle(paceMark, 10f, pt(d, budget * d / days), style = Stroke(width = 5f))
                    for (d in listOf(10, 20)) if (cum.size >= d && cum.size != d) {
                        drawCircle(green, 9f, pt(d, cum[d - 1])); drawCircle(Color.Black.copy(alpha = 0.35f), 4f, pt(d, cum[d - 1]))
                    }
                    if (cum.isNotEmpty()) drawCircle(green, 10f, pt(cum.size, cum.last()))
                }
                Row {
                    Text("${month.month.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US)} 1", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("${money(budget - total).takeIf { budget >= total } ?: "over"} left of ${money(budget)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** Insights' top card: last week in a few lines (the Monday recap). Tap-free: everything on one card. */
@Composable
fun LastWeekCard() {
    val ctx = LocalContext.current
    val monday = LocalDate.now().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val recap by produceState<Pair<String, String>?>(null) { value = withContext(Dispatchers.IO) { Reminders.recap(ctx, monday) } }
    recap?.let { (title, text) ->
        Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer)) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                for (l in text.lines()) {
                    val (name, rest) = l.substringBefore(": ") to l.substringAfter(": ", "")
                    Column { Text(name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(rest, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

/** A section folded to one summary row (Plan's Income and Bills); tap to open it. */
@Composable
fun Fold(key: String, title: String, summary: String, mark: @Composable () -> Unit = {}, content: @Composable () -> Unit) {
    var open by androidx.compose.runtime.saveable.rememberSaveable(key) { mutableStateOf(false) }
    // one tap opens everything, inside the same card (no second drop-down)
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp), shape = RoundedCornerShape(20.dp)) {
        Row(Modifier.clickable { open = !open }.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            mark()
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(if (open) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight, if (open) "Close" else "Open",
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)) { content() }
    }
}

/** A color per budgeted category, in order (Today's rings, Plan's bars); amber and red still take over near and over budget. */
@Composable
fun categoryColors() = (if (isDark()) listOf(0xFF5FD39A, 0xFF8EC9E6, 0xFFB9A6E8, 0xFF7FD8D0, 0xFFF2A7C4)
    else listOf(0xFF2E7D5B, 0xFF2F6F8F, 0xFF6B5BB5, 0xFF2B8A82, 0xFFB0457A)).map { Color(it) }

/** A rounded square with an icon or a few characters: the leading mark on Plan's rows. */
@Composable
fun RowMark(text: String? = null, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Surface(Modifier.size(40.dp), shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.primary) {
        Box(contentAlignment = Alignment.Center) {
            icon?.let { Icon(it, null, Modifier.size(20.dp)) }
            text?.let { Text(it, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold) }
        }
    }
}

/** A Plan spending row: the name and how it stands, and a short bar in the category's color. Tap to open it. */
@Composable
fun PlanRow(name: String, status: String, spent: Long, budget: Long?, color: Color, onClick: () -> Unit, indent: Boolean = false,
            expanded: Boolean? = null) {
    val near = budget != null && budget > 0 && spent * 10 >= budget * 9
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).heightIn(min = 56.dp).padding(start = if (indent) 16.dp else 0.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(name, fontWeight = if (indent) FontWeight.Normal else FontWeight.SemiBold)
            Text(status, style = MaterialTheme.typography.bodySmall,
                color = if (near) budgetColor(spent, budget!!) else MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (budget != null && budget > 0) Box(Modifier.size(90.dp, 8.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth((spent.toFloat() / budget).coerceIn(0f, 1f)).clip(RoundedCornerShape(50))
                .background(if (near) budgetColor(spent, budget) else color))
        } else Text(money(spent), style = MaterialTheme.typography.bodyMedium)
        // says it opens: › closed, ⌄ open
        expanded?.let { Icon(if (it) Icons.Filled.KeyboardArrowDown else Icons.AutoMirrored.Filled.KeyboardArrowRight,
            if (it) "Close" else "Show charges", tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}
