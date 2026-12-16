package com.budgetme

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

/** One notification button: a category, plus the Fun week when the category is budgeted by weekend. */
data class Choice(val categoryId: String, val week: FunWeek? = null) {
    fun encode() = if (week == null) categoryId else "$categoryId@${week.budgetMonth}:${week.week}"
    companion object {
        fun decode(s: String): Choice {
            val (id, w) = s.split('@').let { it[0] to it.getOrNull(1) }
            return Choice(id, w?.split(':')?.let { FunWeek(it[0], it[1].toInt()) })
        }
        fun list(s: String?) = s.orEmpty().split('|').filter { it.isNotEmpty() }.map(::decode)
    }
}

fun amountText(cents: Long) = if (cents == 0L) "Amount pending" else money(cents)
fun money(cents: Long) = (if (cents < 0) "-$" else "$") + "%,.2f".format(Math.abs(cents) / 100.0)
fun monthAbbr(budgetMonth: String) = YearMonth.parse(budgetMonth).month.getDisplayName(TextStyle.SHORT, Locale.US)

/** "Oct 31", "Oct 3–4", "Oct 22–31", "Oct 31–Nov 1". */
fun dayRange(days: Pair<LocalDate, LocalDate>): String {
    val (a, b) = days
    val start = "${a.month.getDisplayName(TextStyle.SHORT, Locale.US)} ${a.dayOfMonth}"
    return when {
        a == b -> start
        a.month == b.month -> "$start–${b.dayOfMonth}"
        else -> "$start–${b.month.getDisplayName(TextStyle.SHORT, Locale.US)} ${b.dayOfMonth}"
    }
}

/**
 * The predictor lives in memory, rebuilt from the DB on start (and after category edits or an import).
 * ponytail: one global lock around the model; fine for one user tapping one notification at a time.
 */
object Brain {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var model: Predictor? = null
    private var cats: List<Category> = emptyList()

    private suspend fun <T> withModel(ctx: Context, block: (Predictor) -> T): T = lock.withLock {
        block(model ?: build(ctx))
    }

    /** Must hold the lock. */
    private suspend fun build(ctx: Context): Predictor {
        val dao = AppDb.get(ctx).dao()
        funWeekMode = loadFunWeekMode(ctx)
        cats = dao.categoryList()
        promptData = null
        val active = cats.filter { !it.archived }
        val ids = active.map { it.id }.toSet()
        return Predictor(active.map { it.spec() }).also { p ->
            dao.aliases().forEach { p.aliases[it.descriptorKey] = it.merchantKey }
            for (t in dao.filed()) if (t.categoryId in ids) p.learn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId!!)
            model = p
        }
    }

    suspend fun reload(ctx: Context) = lock.withLock { model = null; build(ctx) }

    // ---------- settings (SharedPreferences "settings") ----------
    fun prefs(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Keys and tokens. A separate file so cloud backup can leave it out (res/xml/backup_rules.xml). */
    fun secrets(ctx: Context) = ctx.getSharedPreferences("secrets", Context.MODE_PRIVATE)
    fun isSetUp(ctx: Context) = prefs(ctx).getBoolean("setup_done", false)
    /** light = file confident purchases silently, collect the rest for review; strict = ask about everything else. */
    fun isLight(ctx: Context) = prefs(ctx).getString("mode", "strict") == "light"
    fun defaultThreshold(light: Boolean) = if (light) 0.80f else 0.95f  // back-tested: ~95-98% / 100% of those correct
    fun threshold(ctx: Context) = prefs(ctx).getFloat("auto_file", defaultThreshold(isLight(ctx))).toDouble()
    /** How Fun weeks are counted. Changing it affects new purchases and the Month view; filed ones keep their week. */
    fun loadFunWeekMode(ctx: Context) =
        prefs(ctx).getString("fun_weeks", null)?.let { runCatching { FunWeekMode.valueOf(it) }.getOrNull() } ?: FunWeekMode.WEEKENDS
    /** Unspent (or overspent) weekly budget moves to the next week of the same month. */
    fun weekRollover(ctx: Context) = prefs(ctx).getBoolean("week_rollover", false)
    fun setFunWeekMode(ctx: Context, m: FunWeekMode) { prefs(ctx).edit().putString("fun_weeks", m.name).apply(); funWeekMode = m }
    /** Bank apps to listen to. Installs from before setup existed listened to these three. */
    fun enabledBanks(ctx: Context): Set<String> =
        prefs(ctx).getStringSet("banks", null) ?: setOf("com.chase.sig.android", "com.wf.wellsfargomobile", "com.venmo")

    /** First run: seed the chosen category set (an asset file) unless categories already exist. */
    suspend fun setup(ctx: Context, template: String, light: Boolean, banks: Set<String>) {
        val dao = AppDb.get(ctx).dao()
        if (dao.categoryList().isEmpty()) dao.saveAll(categoriesFromJson(ctx.assets.open(template).bufferedReader().readText()))
        prefs(ctx).edit().putString("mode", if (light) "light" else "strict").putFloat("auto_file", defaultThreshold(light))
            .putStringSet("banks", banks).putBoolean("setup_done", true).apply()
        reload(ctx)
    }

    // ---------- LLM tier ----------
    private var promptData: org.json.JSONObject? = null  // promptInputs, rebuilt with the model

    /** Unknown merchant + API key set: ask Claude, blend with the prior. Null (keep the keyword guess) on any failure. */
    private suspend fun askLlm(ctx: Context, merchant: String, cents: Long, date: LocalDate, account: String?, note: String?): Prediction? {
        if (BankSync.backend(ctx).isBlank()) return null  // Claude goes through the backend (Settings > Bank sync)
        val cats = categories(ctx)
        val prompt = lock.withLock { promptData } ?: promptInputs(cats, AppDb.get(ctx).dao().filed())
            .also { p -> lock.withLock { promptData = p } }
        val r = runCatching { Llm.classify(ctx, prompt, purchaseInput(merchant, cents, date, account, note)) }.getOrNull() ?: return null
        val idByName = cats.associate { it.name to it.id }
        val probs = r.probs.mapNotNull { (name, pr) -> idByName[name]?.let { it to pr } }.toMap()
        if (probs.isEmpty()) return null
        return withModel(ctx) { it.blendLlm(probs, cents, date, "llm" + (r.merchantType?.let { t -> ": $t" } ?: "")) }
    }
    suspend fun categories(ctx: Context): List<Category> { withModel(ctx) {}; return cats }

    fun label(c: Choice): String {
        val name = cats.firstOrNull { it.id == c.categoryId }?.name ?: c.categoryId
        return if (c.week == null) name else "$name · ${monthAbbr(c.week.budgetMonth)} Wk ${c.week.week}"
    }

    /** Up to 3 buttons. A weekend-budget category with two possible weeks splits into two buttons. */
    private fun choices(p: Prediction): List<Choice> = p.buttons.flatMap { id ->
        val weekend = cats.firstOrNull { it.id == id }?.period == "weekend_month"
        if (weekend) p.funWeeks.orEmpty().map { Choice(id, it) } else listOf(Choice(id))
    }.take(3)


    /** A new purchase from an alert or typed in: predict, then auto-file or ask. */
    suspend fun ingest(ctx: Context, merchant: String, cents: Long, date: LocalDate, account: String?, raw: String,
                       source: String, note: String? = null, autoFile: Boolean = true): Long? {
        val dao = AppDb.get(ctx).dao()
        if (categories(ctx).none { !it.archived }) return null  // not set up yet; the raw alert is kept for later
        var p = withModel(ctx) { it.predict(merchant, cents, date) }
        if (!p.tier.startsWith("history")) askLlm(ctx, merchant, cents, date, account, note)?.let { p = it }
        val ch = choices(p)
        val t = Txn(source = source, account = account, rawDescriptor = raw, merchant = merchant, amountCents = cents,
            date = date.toString(), budgetMonth = date.month(), status = "needs_review", confidence = p.confidence,
            tier = p.tier, choices = ch.joinToString("|") { it.encode() }, note = note)
        val id = dao.insert(t)
        // Never auto-file when the first button is one of two Fun weeks: the week is the question.
        val splitWeek = ch.size > 1 && ch[0].week != null && ch[1].categoryId == ch[0].categoryId
        // Never auto-file Claude's guesses either: back-test had 20% wrong even at confidence >= 0.80.
        val fromLlm = p.tier.startsWith("llm")
        val th = threshold(ctx)
        if (autoFile && th < 1.0 && p.confidence >= th && ch.isNotEmpty() && !splitWeek && !fromLlm) file(ctx, id, ch[0], "auto_filed")
        else if (isLight(ctx)) refreshReview(ctx)
        else notifyAsk(ctx, t.copy(id = id), ch)
        return id
    }

    /** Set (or change) a transaction's category. Keeps the model in sync: unlearn the old tap, learn the new. */
    suspend fun file(ctx: Context, id: Long, c: Choice, status: String = "confirmed", merchant: String? = null, note: String? = null,
             cents: Long? = null, budgetMonth: String? = null) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        val date = LocalDate.parse(t.date)
        val newMerchant = merchant?.trim()?.takeIf { it.isNotEmpty() } ?: t.merchant
        val newCents = cents ?: t.amountCents
        val teachAlias = newMerchant != t.merchant && t.merchant !in PLACEHOLDER_MERCHANTS
        withModel(ctx) { m ->
            if (t.categoryId != null && t.status != "needs_review") m.unlearn(t.merchant, t.amountCents, date, t.categoryId)
            if (teachAlias) {  // user corrected the name: that descriptor means this merchant from now on
                m.aliases[merchantKey(t.merchant)] = merchantKey(newMerchant)
            }
            m.learn(newMerchant, newCents, date, c.categoryId)
        }
        if (teachAlias) dao.save(MerchantAlias(merchantKey(t.merchant), merchantKey(newMerchant)))
        // a part's new amount comes out of (or goes back to) the original, so together they still match the bank charge
        if (t.splitOf != null && newCents != t.amountCents)
            dao.txn(t.splitOf)?.let { o -> dao.update(o.copy(amountCents = o.amountCents - (newCents - t.amountCents))) }
        val filed = t.copy(merchant = newMerchant, amountCents = newCents, categoryId = c.categoryId, funWeek = c.week?.week,
            budgetMonth = c.week?.budgetMonth ?: budgetMonth ?: date.month(), status = status, note = note ?: t.note)
        dao.update(filed)
        Sheets.request(ctx)
        // both modes: an "Auto-filed as ..." notification (light mode used to file silently, and a purchase that just appeared
        // in a category was confusing). Normal importance, not under Silent; it can be turned off in Android's settings.
        if (status == "auto_filed") notifyFiled(ctx, filed, c) else cancel(ctx, id)
        refreshReview(ctx)
    }

    /** Undo an auto-file: reverse its learning and ask again. */
    suspend fun undo(ctx: Context, id: Long) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        if (t.categoryId != null && t.status != "needs_review")
            withModel(ctx) { it.unlearn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId) }
        val back = t.copy(categoryId = null, funWeek = null, budgetMonth = t.date.substring(0, 7), status = "needs_review")
        dao.update(back)
        Sheets.request(ctx)
        if (isLight(ctx)) refreshReview(ctx) else notifyAsk(ctx, back, Choice.list(t.choices))
    }

    suspend fun delete(ctx: Context, id: Long, fromSheet: Boolean = false) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        if (t.categoryId != null && t.status != "needs_review")
            withModel(ctx) { it.unlearn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId) }
        // a part goes back into the original (un-split); deleting an original takes its parts with it
        t.splitOf?.let { o -> dao.txn(o)?.let { dao.update(it.copy(amountCents = it.amountCents + t.amountCents)) } }
        for (p in dao.parts(t.id)) delete(ctx, p.id, fromSheet)
        dao.delete(t); cancel(ctx, id); refreshReview(ctx)
        if (!fromSheet) Sheets.request(ctx)
    }

    /**
     * Split a purchase across categories: it keeps `keep` and what isn't split off; each part becomes its own purchase
     * (its own sheet row), linked to it. Parts must leave the original something.
     */
    suspend fun split(ctx: Context, id: Long, keep: Choice, parts: List<Pair<Choice, Long>>) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        val total = parts.sumOf { it.second }
        if (parts.isEmpty() || parts.any { it.second <= 0 } || total >= t.amountCents) return
        file(ctx, id, keep, cents = t.amountCents - total, budgetMonth = t.budgetMonth)
        for ((c, cents) in parts) {
            val pid = dao.insert(t.copy(id = 0, source = "split", amountCents = cents, categoryId = null, funWeek = null, status = "needs_review",
                sheetHash = null, feedId = null, splitOf = t.id, cardPaidCents = 0, note = listOfNotNull(t.note, "split").joinToString(", "),
                createdAt = System.currentTimeMillis()))
            file(ctx, pid, c, budgetMonth = LocalDate.parse(t.date).month())
        }
    }

    // ---------- sheet sync (Sheets.kt): changes made in the spreadsheet, applied without notifications or aliases ----------

    /** A sheet purchase with the same amount that no alert has claimed yet: maybe this alert's purchase, typed in by hand. */
    suspend fun sheetTwin(ctx: Context, t: Txn): Txn? {
        if (t.source != "alert" || t.sheetHash != null || t.amountCents == 0L) return null
        val d = LocalDate.parse(t.date)
        val months = (funWeekOptions(d).map { it.budgetMonth } + d.month()).distinct()
        return AppDb.get(ctx).dao().unpairedSheetTxns(t.amountCents, months)
            .minByOrNull { Math.abs(java.time.temporal.ChronoUnit.DAYS.between(d, LocalDate.parse(it.date))) }
    }

    /** The user confirmed the alert is a purchase already in the sheet: keep the sheet's copy. */
    suspend fun mergeIntoSheet(ctx: Context, alertId: Long, sheetTxnId: Long) {
        AppDb.get(ctx).dao().repointAlerts(alertId, sheetTxnId)
        delete(ctx, alertId, fromSheet = true)
    }

    /** A purchase typed into the sheet. Returns its id; the sheet hash is set once the id is written back. */
    suspend fun addFromSheet(ctx: Context, t: Txn): Long {
        val id = AppDb.get(ctx).dao().insert(t)
        withModel(ctx) { it.learn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId!!) }
        return id
    }

    /** The sheet's version of a purchase wins: relearn if anything the model sees changed. */
    suspend fun applyFromSheet(ctx: Context, old: Txn, new: Txn, hash: String) {
        val dao = AppDb.get(ctx).dao()
        if (txnState(old) != txnState(new) || old.status == "needs_review") withModel(ctx) { m ->
            if (filed(old)) m.unlearn(old.merchant, old.amountCents, LocalDate.parse(old.date), old.categoryId!!)
            m.learn(new.merchant, new.amountCents, LocalDate.parse(new.date), new.categoryId!!)
        }
        dao.update(new.copy(sheetHash = hash))
        if (old.status == "needs_review") { cancel(ctx, old.id); refreshReview(ctx) }
    }

    // ---------- bank balance (Budget.kt) ----------

    /** Paying off the card: these charges now count toward the bank balance (sheet: Credit Card -> WellsFargo column). */
    suspend fun setCardPaid(ctx: Context, ids: Collection<Long>, paid: Boolean, lineIds: Collection<Long> = emptyList()) {
        val dao = AppDb.get(ctx).dao()
        if (ids.isNotEmpty()) dao.setCardPaid(ids.toList(), paid)
        if (lineIds.isNotEmpty()) dao.setLinesOnCard(lineIds.toList(), !paid)
        Sheets.request(ctx)
    }

    /**
     * A purchase that's really a Monthly bill: its amount goes into that bill's actual (on the card if the purchase was),
     * and it stops being a purchase (unlearned, and its row leaves the sheet's purchase sections).
     */
    /** Paid from a Saving-for bucket: out of every category, the surplus and the sheet (the Save lines already counted it). */
    suspend fun payFromSavings(ctx: Context, id: Long, bucket: String) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        if (filed(t)) withModel(ctx) { it.unlearn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId!!) }
        dao.update(t.copy(status = "saved_buy", categoryId = null, funWeek = null, tier = "saved:$bucket", note = "$bucket (from savings)"))
        cancel(ctx, id); refreshReview(ctx); Sheets.request(ctx)
    }

    suspend fun fileAsBill(ctx: Context, id: Long, month: String, lineId: Long?, newName: String, cents: Long? = null) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id) ?: return
        val amount = cents ?: t.amountCents
        if (filed(t)) withModel(ctx) { it.unlearn(t.merchant, t.amountCents, LocalDate.parse(t.date), t.categoryId!!) }
        val line = lineId?.let { dao.line(it) }
            ?: Line(month = month, section = "fixed", name = newName.ifBlank { t.merchant }, estimateCents = null, actualCents = null, sort = 1000)
        val onCard = isCard(t) && !t.cardPaid
        dao.save(line.copy(actualCents = (line.actualCents ?: 0) + amount, onCard = if (line.actualCents == null || line.actualCents == 0L) onCard else line.onCard))
        dao.update(t.copy(status = "bill_filed", categoryId = null, funWeek = null, amountCents = amount, note = "${line.name} (${monthAbbr(month)} bill)"))
        cancel(ctx, id); refreshReview(ctx); Sheets.request(ctx)
    }

    /** renamedFrom: rename every month's line of that name too, and the sheet's TEMPLATE row on the next sync. */
    /** Card payment: whole items marked paid, plus part of one purchase. A purchase whose paid part reaches its amount is paid. */
    suspend fun recordCardPayment(ctx: Context, txnIds: List<Long>, lineIds: List<Long>, partial: Pair<Long, Long>?) {
        val dao = AppDb.get(ctx).dao()
        if (txnIds.isNotEmpty()) dao.setCardPaid(txnIds, true)
        if (lineIds.isNotEmpty()) dao.setLinesOnCard(lineIds, false)
        partial?.let { (id, cents) ->
            val t = dao.txn(id) ?: return@let
            val paid = t.cardPaidCents + cents
            if (paid >= t.amountCents) dao.setCardPaid(listOf(id), true) else dao.setCardPaidCents(id, paid)
        }
        Sheets.request(ctx)
    }

    /** Before a sheet sync: the month's Account Transfers line matches its transfers (made when the first one comes). */
    suspend fun refreshTransfersLine(ctx: Context, month: String) {
        val dao = AppDb.get(ctx).dao()
        val cents = transfersLineCents(dao.transfersIn(month))
        val lines = dao.lineList(month)
        val l = lines.firstOrNull { isTransfersLine(it) && !it.deleted }
        if (l == null && cents != 0L) dao.save(Line(month = month, section = "income", name = TRANSFERS_LINE, estimateCents = null,
            actualCents = cents, sort = (lines.maxOfOrNull { it.sort } ?: 0) + 1, inSurplus = false))
        else if (l != null && (l.actualCents ?: 0L) != cents) dao.save(l.copy(actualCents = cents))
    }

    suspend fun saveLine(ctx: Context, l: Line, renamedFrom: String? = null) {
        val dao = AppDb.get(ctx).dao()
        dao.save(l)
        if (renamedFrom != null && renamedFrom != l.name) {
            dao.renameLines(l.section, renamedFrom, l.name)
            val p = prefs(ctx)
            p.edit().putStringSet("template_renames", p.getStringSet("template_renames", emptySet())!! + "${l.section}|$renamedFrom|${l.name}").apply()
        }
        Sheets.request(ctx)
    }

    /** Lines already in the sheet stay as a marker until the sync has cleared their row. */
    suspend fun deleteLine(ctx: Context, l: Line) {
        val dao = AppDb.get(ctx).dao()
        if (l.sheetHash == null) dao.delete(l) else dao.save(l.copy(deleted = true))
        Sheets.request(ctx)
    }
    /** Delete a line the way Savings.deletePlan says (a finished bucket's lines go together); false if it can't be. */
    suspend fun deleteLines(ctx: Context, l: Line): Boolean {
        val all = Savings.deletePlan(ctx, l) ?: return false
        for (x in all) deleteLine(ctx, x)
        return true
    }

    /** A new month starts with last month's Income and Monthly lines: same names and estimates, no actuals yet. */
    suspend fun startMonthLines(ctx: Context, month: String) {
        val dao = AppDb.get(ctx).dao()
        if (month < YearMonth.now().toString()) return
        if (dao.lineList(month).isEmpty()) {
            val prev = dao.lineList(YearMonth.parse(month).minusMonths(1).toString())
            for (l in prev) dao.save(l.copy(id = 0, month = month, actualCents = null, sheetHash = null, onCard = false,
                estimateCents = if (isComputed(l)) null else l.estimateCents))
        }
        // as many paycheck lines as the pay schedule has paydays this month
        val schedule = paySchedule(ctx) ?: return
        val (add, remove) = paycheckChanges(dao.lineList(month), month, paychecksIn(YearMonth.parse(month), schedule, payAnchor(ctx)))
        for (l in add) dao.save(l)
        for (l in remove) deleteLine(ctx, l)
        if (add.isNotEmpty()) Sheets.request(ctx)
    }

    fun paySchedule(ctx: Context) = prefs(ctx).getString("pay_schedule", null)?.let { runCatching { PaySchedule.valueOf(it) }.getOrNull() }
    fun payAnchor(ctx: Context) = prefs(ctx).getString("pay_anchor", null)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
    fun setPaySchedule(ctx: Context, s: PaySchedule, anchor: LocalDate?) =
        prefs(ctx).edit().putString("pay_schedule", s.name).apply { if (anchor != null) putString("pay_anchor", anchor.toString()) else remove("pay_anchor") }.apply()

    /** The month's closing balance (M14), following the carry-over back as far as the app has data. Null = no data. */
    suspend fun monthBalance(ctx: Context, month: String, depth: Int = 0): Balance? {
        val dao = AppDb.get(ctx).dao()
        val lines = dao.lineList(month); val filed = dao.monthList(month)
        if (lines.isEmpty() && filed.isEmpty()) return null
        val needPrev = lines.none { isComputed(it) && it.actualCents != null }
        // the month on screen also shows last month's surplus, so it always looks one month back; deeper only for the balance
        val prev = if ((needPrev || depth == 0) && depth < 24) monthBalance(ctx, YearMonth.parse(month).minusMonths(1).toString(), depth + 1) else null
        val budgeted = categories(ctx).filter { it.budgetCents != null }.map { it.id }.toSet()
        return balance(lines, filed, dao.unfiledBankList(month), if (needPrev) prev?.total else null, budgeted, dao.depositsIn(month), prev?.surplus,
            dao.transfersIn(month))
    }

    /** Drop everything still waiting for a category (never filed, so nothing to unlearn or remove from the sheet). */
    suspend fun clearInbox(ctx: Context) {
        val dao = AppDb.get(ctx).dao()
        for (id in dao.inboxIds()) cancel(ctx, id)
        dao.deleteInbox(); refreshReview(ctx)
    }

    suspend fun importHistory(ctx: Context, csv: String): Int {
        val dao = AppDb.get(ctx).dao()
        // months already linked to the sheet come from the sheet; re-importing them would orphan their row ids
        val linked = dao.linkedMonths().toSet()
        val rows = historyFromCsv(csv, categories(ctx)).filter { it.budgetMonth !in linked }
        dao.deleteHistory(); dao.insertAll(rows); reload(ctx)
        return rows.size
    }

    /** Merge: move all history to the target, archive the source. */
    suspend fun merge(ctx: Context, from: Category, to: String) {
        val dao = AppDb.get(ctx).dao()
        dao.moveCategory(from.id, to); dao.save(from.copy(archived = true)); reload(ctx)
    }

    suspend fun onAlert(ctx: Context, pkg: String, account: String, title: String, text: String, postedAt: Long) {
        val dao = AppDb.get(ctx).dao()
        if (pkg !in enabledBanks(ctx) || dao.seenAlert(pkg, text, postedAt - 10 * 60_000) > 0) return  // banks re-post/update the same alert
        val id = handleAlert(ctx, pkg, account, title, text, postedAt)
        dao.insert(RawAlert(pkg = pkg, title = title, text = text, postedAt = postedAt, txnId = id))
    }

    /** Purchase, deposit or balance. Returns the txn id, -1 for a balance alert, null if not recognized. */
    private suspend fun handleAlert(ctx: Context, pkg: String, account: String, title: String, text: String, postedAt: Long): Long? {
        val date = java.time.Instant.ofEpochMilli(postedAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        venmoBalance(pkg, text)?.let { prefs(ctx).edit().putLong("venmo_balance_cents", it).putLong("venmo_balance_at", postedAt).apply(); return -1 }
        if (pkg == "com.venmo") parseAlert(pkg, title, text)?.let { p ->
            val known = prefs(ctx).takeIf { it.contains("venmo_balance_cents") }?.getLong("venmo_balance_cents", 0)
            if (venmoFromBalance(known, p.cents)) {  // paid from the Venmo balance: not tracked anywhere
                prefs(ctx).edit().putLong("venmo_balance_cents", known!! - p.cents).apply()
                return -2
            }
            // probably from the bank, but not certain: ask, never auto-file
            return ingest(ctx, p.merchant, p.cents, date, account, text.trim(), "alert", p.note, autoFile = false)
        }
        return when (val b = parseBankAlert(pkg, text)) {
            is BalanceAlert -> { setBankBalance(ctx, b.cents, postedAt); -1 }
            is CardPaymentAlert -> { BankSync.recordPaymentFromAlert(ctx, b.cents, date); -1 }
            is DepositAlert -> addDeposit(ctx, b, date, account, text.trim())
            null -> ingestAlert(ctx, pkg, account, title, text, postedAt)
        }
    }

    // ---------- money in: deposits and the daily balance ----------

    private fun setBankBalance(ctx: Context, cents: Long, at: Long) {
        val p = prefs(ctx)
        if (at > p.getLong("bank_balance_at", 0)) p.edit().putLong("bank_balance_cents", cents).putLong("bank_balance_at", at).apply()
    }

    /**
     * live: the bank's available balance from the bank sync, at `at`; otherwise the daily alert's balance for the end of asOf.
     * onItsWay: what the app has counted that the bank can't show yet (a card payment it hasn't taken, a purchase from the
     * last 3 days not in the feed); when the gap is exactly that, they agree.
     */
    data class BankCheck(val bankCents: Long, val asOf: LocalDate, val appCents: Long, val live: Boolean = false, val at: Long = 0,
                         val onItsWay: Long = 0, val holds: Long = 0, val nextMonth: Long = 0, val saved: Long = 0,
                         val savedFor: List<String> = emptyList()) {
        /**
         * holds: merchants' temporary charges the bank is holding, which BudgetMe doesn't count; they clear by themselves.
         * nextMonth: what the bank already has from this month that counts toward next month (an end-of-month paycheck).
         */
        val off get() = bankCents - appCents - onItsWay + holds - nextMonth - saved  // saved: in the bank, set aside in BudgetMe
    }

    /** Purchases paid from savings but still on the card: BudgetMe counted them when they were saved, the bank hasn't paid yet. */
    suspend fun savedBuysOnCard(ctx: Context) = AppDb.get(ctx).dao().unpaidCardList().filter { it.status == "saved_buy" }.sumOf(::cardPart)

    /** Bank purchases from the last 3 days the bank feed hasn't shown yet (typed in, a Venmo alert): counted by the app, not yet by the bank. */
    suspend fun purchasesOnTheirWay(ctx: Context, month: String, today: LocalDate = LocalDate.now()): Long {
        val dao = AppDb.get(ctx).dao()
        return (dao.monthList(month) + dao.unfiledBankList(month)).filter { t ->
            t.feedId == null && t.splitOf == null && !isCard(t) && bankPart(t) > 0 && !LocalDate.parse(t.date).isBefore(today.minusDays(3))
        }.sumOf(::bankPart)
    }

    /** The checking account's available balance as of the last bank sync (counts pending charges, like the app does). */
    fun setLiveBalance(ctx: Context, cents: Long, at: Long) =
        prefs(ctx).edit().putLong("live_balance_cents", cents).putLong("live_balance_at", at).apply()

    /**
     * The latest ending-balance alert against the app's balance at the same moment (end of the day before the alert):
     * this month's balance minus bank activity dated after that day. ponytail: bills and income lines have no dates,
     * so one entered today shows as a difference until tomorrow's alert.
     */
    suspend fun bankCheck(ctx: Context, month: String): BankCheck? {
        val p = prefs(ctx)
        // the bank sync's balance, when it's newer than the alert: today's balance against the app's balance now
        val liveAt = p.getLong("live_balance_at", 0)
        if (liveAt > p.getLong("bank_balance_at", 0) && month == LocalDate.now().month()) {
            val b = monthBalance(ctx, month) ?: return null
            val sv = Savings.state(ctx, month)
            return BankCheck(p.getLong("live_balance_cents", 0), LocalDate.now(), b.total, live = true, at = liveAt,
                onItsWay = BankSync.paymentsOnTheirWay(ctx) + purchasesOnTheirWay(ctx, month) + savedBuysOnCard(ctx),
                holds = BankSync.holdsCents(ctx), saved = sv.setAside, savedFor = sv.names,
                nextMonth = AppDb.get(ctx).dao().aheadList(month).filter { it.date <= LocalDate.now().toString() }.sumOf(::bankEffect))
        }
        val at = p.getLong("bank_balance_at", 0).takeIf { it > 0 } ?: return null
        val asOf = java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault()).toLocalDate().minusDays(1)
        if (asOf.month() != month) return null
        val dao = AppDb.get(ctx).dao()
        val b = monthBalance(ctx, month) ?: return null
        val later = { t: Txn -> t.date > asOf.toString() }
        val outLater = dao.monthList(month).filter(later).sumOf(::bankPart) +
            dao.unfiledBankList(month).filter(later).sumOf { it.amountCents }
        val inLater = dao.depositsIn(month).filter(later).sumOf { it.amountCents }
        // already in the bank but counted toward next month (an end-of-month paycheck, a purchase filed to next month)
        val early = dao.aheadList(month).filter { !later(it) }.sumOf(::bankEffect)
        val sv = Savings.state(ctx, month)
        return BankCheck(p.getLong("bank_balance_cents", 0), asOf, b.total + outLater - inLater, nextMonth = early,
            onItsWay = savedBuysOnCard(ctx), saved = sv.setAside, savedFor = sv.names)
    }

    // ---------- transfers between your own accounts (Inbox > Transfers to file) ----------

    /** A transfer from the bank feed: waits under Transfers to file, already counted in the balance. */
    suspend fun addTransfer(ctx: Context, f: FeedTxn): Long {
        val id = AppDb.get(ctx).dao().insert(Txn(source = "feed", account = f.account, rawDescriptor = f.raw, merchant = f.merchant,
            amountCents = f.cents, date = f.date.toString(), budgetMonth = f.date.month(), status = "transfer", tier = "transfer", feedId = f.id))
        refreshReview(ctx); return id
    }
    /** "Moved to / from my account": a transfer, recorded. The balance already counts it; budgets and surplus don't. */
    suspend fun fileTransfer(ctx: Context, id: Long) {
        val dao = AppDb.get(ctx).dao(); val t = dao.txn(id) ?: return
        dao.update(t.copy(status = "transfer_filed")); refreshReview(ctx); Sheets.request(ctx)
    }
    /** The bill a transfer pays (a savings fund, a loan): that bill is paid, and the next time this transfer appears it's suggested first. */
    suspend fun transferPaysBill(ctx: Context, id: Long, line: Line) {
        val t = AppDb.get(ctx).dao().txn(id) ?: return
        prefs(ctx).edit().putString("transfer_bill_" + merchantKey(t.rawDescriptor), line.name).apply()
        fileAsBill(ctx, id, t.budgetMonth, line.id, line.name)
    }
    /**
     * What's different > "Mark <bill> paid" on a bank payment or transfer: the bill is paid and stays linked to that bank
     * transaction (a bill_filed entry with its feed id), so the posted version of a pending one isn't counted again.
     */
    suspend fun payBillFromBank(ctx: Context, f: FeedTxn, line: Line) {
        val id = AppDb.get(ctx).dao().insert(Txn(source = "feed", account = f.account, rawDescriptor = f.raw, merchant = f.merchant,
            amountCents = f.cents, date = f.date.toString(), budgetMonth = line.month, status = "transfer", tier = "transfer", feedId = f.id))
        transferPaysBill(ctx, id, line)
    }
    fun learnedBill(ctx: Context, raw: String) = prefs(ctx).getString("transfer_bill_" + merchantKey(raw), null)
    /** Not a transfer after all: money out becomes a purchase to categorize, money in a deposit to file. */
    suspend fun transferIsntOne(ctx: Context, id: Long) {
        val dao = AppDb.get(ctx).dao(); val t = dao.txn(id) ?: return
        if (t.amountCents < 0) { dao.update(t.copy(status = "deposit", amountCents = -t.amountCents, tier = "deposit")); refreshReview(ctx); return }
        dao.delete(t)
        ingest(ctx, t.merchant, t.amountCents, LocalDate.parse(t.date), t.account, t.rawDescriptor, "feed", autoFile = false)
            ?.let { newId -> t.feedId?.let { dao.setFeedId(newId, it) } }
    }

    /** A deposit seen only in the bank ("what's different" > Add as deposit): it waits under Deposits to file like an alert's. */
    suspend fun addBankDeposit(ctx: Context, f: FeedTxn): Long {
        val id = AppDb.get(ctx).dao().insert(Txn(source = "feed", account = f.account, rawDescriptor = f.raw, merchant = f.merchant,
            amountCents = -f.cents, date = f.date.toString(), budgetMonth = f.date.month(), status = "deposit", tier = "deposit", feedId = f.id))
        refreshReview(ctx); return id
    }

    private suspend fun addDeposit(ctx: Context, d: DepositAlert, date: LocalDate, account: String, raw: String): Long {
        // the bank sync already brought this money in (a transfer from your other account, maybe filed already): not twice
        sameMoneyIn(AppDb.get(ctx).dao().txnsSince(date.minusDays(3).toString()), d.cents, date, account, fromFeed = true)?.let { return it.id }
        val name = when (d.kind) { "paycheck" -> "Paycheck"; "zelle" -> "Zelle"; else -> "Deposit" }
        val t = Txn(source = "alert", account = account, rawDescriptor = raw, merchant = name, amountCents = d.cents,
            date = date.toString(), budgetMonth = date.month(), status = "deposit", tier = d.kind)
        val id = AppDb.get(ctx).dao().insert(t)
        if (isLight(ctx)) refreshReview(ctx) else notifyDeposit(ctx, t.copy(id = id))
        return id
    }

    /** Which month a deposit most likely counts toward: a paycheck after this month's paychecks are all in goes to next month. */
    suspend fun depositMonth(ctx: Context, t: Txn): String {
        val next = YearMonth.parse(t.budgetMonth).plusMonths(1).toString()
        if (t.tier != "paycheck" || !paycheckGoesToNextMonth(AppDb.get(ctx).dao().lineList(t.budgetMonth))) return t.budgetMonth
        startMonthLines(ctx, next)  // make sure next month has its lines to file into
        return next
    }

    suspend fun depositChoices(ctx: Context, t: Txn, month: String? = null): List<Line> =
        depositGuess(AppDb.get(ctx).dao().lineList(month ?: depositMonth(ctx, t)), t.amountCents, t.tier ?: "deposit")

    /** File a deposit into an income line: its actual goes up by the deposit (unless it already shows exactly this amount). */
    suspend fun fileDeposit(ctx: Context, id: Long, lineId: Long?, month: String? = null) {
        val dao = AppDb.get(ctx).dao()
        val t = dao.txn(id)?.takeIf { it.status == "deposit" } ?: return
        val line = lineId?.let { dao.line(it) }
            ?: Line(month = month ?: t.budgetMonth, section = "income", name = t.merchant, estimateCents = null, actualCents = null, sort = 1000)
        if (line.actualCents != t.amountCents) dao.save(line.copy(actualCents = (line.actualCents ?: 0) + t.amountCents))
        // budgetMonth = the month it counts toward; date stays the day it reached the bank (for the daily balance check)
        dao.update(t.copy(status = "deposit_filed", note = line.name, budgetMonth = line.month))
        cancel(ctx, id); refreshReview(ctx); Sheets.request(ctx)
    }

    private suspend fun notifyDeposit(ctx: Context, t: Txn) {
        val hide = Lock.hideDetails(ctx)
        val b = Notification.Builder(ctx, "ask").setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (hide) "New deposit" else "${money(t.amountCents)} deposited")
            .setContentText(if (hide) "Tap to say which income it is" else "${t.account ?: ""} · which income is this?")
            .setContentIntent(open(ctx, t.id)).setAutoCancel(true)
        if (!hide) for (l in depositChoices(ctx, t).take(3)) b.addAction(  // an income line can name an employer
            Notification.Action.Builder(null, l.name, action(ctx, t.id, "deposit/${l.id}")).build())
        nm(ctx).notify(t.id.toInt(), b.build())
    }

    private suspend fun ingestAlert(ctx: Context, pkg: String, account: String, title: String, text: String, postedAt: Long): Long? {
        val p = parseAlert(pkg, title, text) ?: return null
        val date = java.time.Instant.ofEpochMilli(postedAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate()
        return ingest(ctx, p.merchant, p.cents, date, account, text.trim(), "alert", p.note)
    }

    /** Run the current parser over alerts it didn't recognize before (after a parser update). */
    /**
     * Settings > Captured alerts > Parse again: alerts from the last week that nothing recognized, run through today's
     * parsers. Only the last week: older unrecognized alerts are from before a parser existed and were dealt with by hand
     * (re-parsing them all once brought back weeks-old purchases and deposits).
     */
    suspend fun reparse(ctx: Context): Int {
        val dao = AppDb.get(ctx).dao()
        val since = System.currentTimeMillis() - java.util.concurrent.TimeUnit.DAYS.toMillis(7)
        var n = 0
        for (a in dao.unparsedAlerts().filter { it.postedAt >= since }) {
            val id = handleAlert(ctx, a.pkg, BANKS[a.pkg]?.label ?: continue, a.title, a.text, a.postedAt) ?: continue
            dao.update(a.copy(txnId = id)); n++
        }
        return n
    }

    // ---------- notifications ----------

    /** At app start: the channels exist (and old silent ones are gone) before the first notification, so Settings shows them. */
    fun setUpChannels(ctx: Context) { nm(ctx); BankSync.paymentsChannel(ctx) }

    private fun nm(ctx: Context): NotificationManager {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ask", "Categorize purchases", NotificationManager.IMPORTANCE_HIGH))
        // Normal importance, so they show with the other notifications instead of under Silent. Android won't let an app
        // raise an existing channel, so these are new ids; the old low-importance ones ("filed", "review") are removed.
        nm.createNotificationChannel(NotificationChannel(FILED, "Auto-filed purchases", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(REVIEW, "Purchases to review (light mode)", NotificationManager.IMPORTANCE_DEFAULT))
        nm.deleteNotificationChannel("filed"); nm.deleteNotificationChannel("review")
        return nm
    }

    private fun cancel(ctx: Context, id: Long) = nm(ctx).cancel(id.toInt())

    private const val REVIEW_ID = Int.MAX_VALUE
    private const val FILED = "filed_v2"
    private const val REVIEW = "review_v2"

    /** Light mode: one quiet notification, "N purchases to review", instead of one per purchase. */
    suspend fun refreshReview(ctx: Context) {
        val n = AppDb.get(ctx).dao().inboxCount()
        if (n == 0) Streak.mark(ctx)
        if (!isLight(ctx) || n == 0) return nm(ctx).cancel(REVIEW_ID)
        nm(ctx).notify(REVIEW_ID, Notification.Builder(ctx, REVIEW).setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("$n purchase${if (n == 1) "" else "s"} to review").setContentText("Tap to categorize")
            .setContentIntent(openTab(ctx, REVIEW_ID, 1))
            .setOnlyAlertOnce(true).build())
    }

    /** Tapping a notification opens this tab: 1 Sort, 2 Plan, 3 Insights. code: unique per notification. */
    fun openTab(ctx: Context, code: Int, tab: Int): PendingIntent = PendingIntent.getActivity(ctx, code,
        Intent(ctx, MainActivity::class.java).putExtra("tab", tab).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun open(ctx: Context, id: Long) = PendingIntent.getActivity(ctx, id.toInt(),
        Intent(ctx, MainActivity::class.java).putExtra("txn", id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    // Unique data URI per button so Android doesn't merge the PendingIntents.
    private fun action(ctx: Context, id: Long, what: String) = PendingIntent.getBroadcast(ctx, 0,
        Intent(ctx, ActionReceiver::class.java).setData(Uri.parse("budgetme://$id/$what")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun base(ctx: Context, t: Txn, channel: String) = Notification.Builder(ctx, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(if (Lock.hideDetails(ctx)) "New purchase" else "${amountText(t.amountCents)} · ${t.merchant}")
        .setContentIntent(open(ctx, t.id))
        .setAutoCancel(true)

    private suspend fun notifyAsk(ctx: Context, t: Txn, ch: List<Choice>) {
        // what the likeliest category would have left: "Fun Wk 1: $118 → $76 left"
        val impact = if (Lock.hideDetails(ctx)) "Choose a category, or tap to see it" else ch.firstOrNull()?.let { runCatching { budgetImpact(ctx, t, it) }.getOrNull() }
        val b = base(ctx, t, "ask").setContentText(impact ?: listOfNotNull(t.account, t.note).joinToString(" · ").ifEmpty { "Tap to choose a category" })
        for (c in ch) b.addAction(Notification.Action.Builder(null, label(c), action(ctx, t.id, "file/" + Uri.encode(c.encode()))).build())
        nm(ctx).notify(t.id.toInt(), b.build())
    }

    private fun notifyFiled(ctx: Context, t: Txn, c: Choice) {
        val b = base(ctx, t, FILED).setContentText("Auto-filed as ${label(c)}")
            .addAction(Notification.Action.Builder(null, "Undo", action(ctx, t.id, "undo")).build())
        nm(ctx).notify(t.id.toInt(), b.build())
    }
}

class ActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val seg = intent.data?.pathSegments.orEmpty()
        val id = intent.data?.host?.toLongOrNull() ?: return
        val pending = goAsync()  // keep the receiver alive while we write to the database
        Brain.scope.launch {
            try {
                when (seg.firstOrNull()) {
                    "file" -> Brain.file(ctx, id, Choice.decode(seg[1]))
                    "undo" -> Brain.undo(ctx, id)
                    "deposit" -> Brain.fileDeposit(ctx, id, seg[1].toLongOrNull())
                    "undopay" -> BankSync.undoCardPayment(ctx, id)
                }
            } finally { pending.finish() }
        }
    }
}
