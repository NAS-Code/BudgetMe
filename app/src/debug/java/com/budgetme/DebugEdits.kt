package com.budgetme

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch
import java.time.LocalDate

/**
 * Debug builds only. Data fixes sent from the computer, applied through the app's own code paths (sheet sync, model,
 * notifications), because swapping the database file isn't safe while the notification listener keeps the app running.
 * Edits and deletes must state the purchase's current amount (expect); a mismatch changes nothing.
 *
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op delete --el id 12 --el expect 1000
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op amount --el id 12 --el expect 1200 --el cents 1000
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op add --es merchant "Shop" --el cents 250 --es date 2026-11-01 \
 *       --es account "Wells Fargo" --es category transportation
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op sync     (a bank sync now, like Settings > Sync now)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op check    (Plaid re-checks the banks, then a sync, like Check the bank now)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op sheet    (a sheet sync now, like Settings > Google Sheet > Sync now)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op diff     (this month's "what's different", one line per item)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op undopay --el key 1700000000000   (a recorded payment's Undo)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op pay --el cents 25000   (Pay card with its pre-ticked charges)
 *   adb shell am broadcast -n com.budgetme/.DebugEdits --es op llm --es merchant "Shop" --el cents 1200   (Claude's guess via the
 *       backend for a made-up purchase today; nothing is saved)
 * Results: adb logcat -s BudgetMeDebug
 */
class DebugEdits : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        val pending = goAsync()
        Brain.scope.launch {
            val result = runCatching { apply(app, intent) }.getOrElse { "error: ${it.message}" }
            Log.i("BudgetMeDebug", "${intent.getStringExtra("op")}: $result")
            pending.finish()
        }
    }

    private suspend fun apply(ctx: Context, i: Intent): String {
        val dao = AppDb.get(ctx).dao()
        return when (i.getStringExtra("op")) {
            "delete", "amount" -> {
                val id = i.getLongExtra("id", -1)
                val t = dao.txn(id) ?: return "no purchase #$id"
                val expect = i.getLongExtra("expect", Long.MIN_VALUE)
                if (t.amountCents != expect) return "#$id is ${t.amountCents}, expected $expect: unchanged"
                if (i.getStringExtra("op") == "delete") { Brain.delete(ctx, id); "deleted #$id" }
                else {
                    val cents = i.getLongExtra("cents", -1).takeIf { it >= 0 } ?: return "missing cents"
                    val cat = t.categoryId ?: return "#$id isn't filed: unchanged"
                    Brain.file(ctx, id, Choice(cat, t.funWeek?.let { FunWeek(t.budgetMonth, it) }), t.status, cents = cents, budgetMonth = t.budgetMonth)
                    "#$id ${t.amountCents} -> $cents"
                }
            }
            "cardpaid" -> {  // a card charge paid off or not (--el id <txn> --el expect <cents> --ez paid true|false), like its checkbox
                val t = dao.txn(i.getLongExtra("id", -1)) ?: return "no purchase"
                if (t.amountCents != i.getLongExtra("expect", Long.MIN_VALUE)) return "#${t.id} is ${t.amountCents}: unchanged"
                val paid = i.getBooleanExtra("paid", false)
                Brain.setCardPaid(ctx, listOf(t.id), paid); "#${t.id} ${t.merchant} paid off: $paid"
            }
            "delline" -> {  // delete a Plan line (--el id <line> --el expect <actual cents>), the way Plan's Delete does
                val l = dao.line(i.getLongExtra("id", -1)) ?: return "no line"
                if (l.actualCents != i.getLongExtra("expect", Long.MIN_VALUE)) return "${l.name} is ${l.actualCents}: unchanged"
                if (Brain.deleteLines(ctx, l)) "deleted ${l.name} (${l.month})" else "${l.name} can't be deleted"
            }
            "paybill" -> {  // a filed transfer refiled as paying a bill (--el id <txn> --el line <line id>)
                val t = dao.txn(i.getLongExtra("id", -1))?.takeIf { it.status == "transfer_filed" } ?: return "not a filed transfer"
                val line = dao.line(i.getLongExtra("line", -1)) ?: return "no line"
                Brain.transferPaysBill(ctx, t.id, line); "#${t.id} pays ${line.name} (${line.month})"
            }
            "add" -> {
                val merchant = i.getStringExtra("merchant") ?: return "missing merchant"
                val cents = i.getLongExtra("cents", -1).takeIf { it > 0 } ?: return "missing cents"
                val date = LocalDate.parse(i.getStringExtra("date") ?: return "missing date")
                val cat = i.getStringExtra("category") ?: return "missing category"
                // --es category inbox: leave it in Sort, uncategorized (a test purchase to file or split by hand)
                if (cat == "inbox") return Brain.ingest(ctx, merchant, cents, date, i.getStringExtra("account"), merchant, "manual", autoFile = false)
                    ?.let { "added #$it to Sort" } ?: "not added (app not set up)"
                if (Brain.categories(ctx).none { it.id == cat }) return "no category $cat"
                val id = Brain.ingest(ctx, merchant, cents, date, i.getStringExtra("account"), merchant, "manual", autoFile = false)
                    ?: return "not added (app not set up)"
                Brain.file(ctx, id, Choice(cat), "confirmed")
                "added #$id"
            }
            "sync" -> BankSync.sync(ctx)
            "lock" -> {  // app lock or hidden notification details on/off (--ez on true|false, --es what app_lock|hide_details)
                val what = i.getStringExtra("what")?.takeIf { it in setOf("app_lock", "hide_details") } ?: return "what: app_lock or hide_details"
                Brain.prefs(ctx).edit().putBoolean(what, i.getBooleanExtra("on", false)).apply(); "$what ${i.getBooleanExtra("on", false)}"
            }
            "pushreg" -> {  // register this phone for push again (Push.kt), e.g. to have the backend re-set webhooks
                Brain.secrets(ctx).edit().remove("push_registered").apply(); Push.ensure(ctx); "registering"
            }
            "llm" -> {
                val merchant = i.getStringExtra("merchant") ?: return "missing merchant"
                val r = Llm.classify(ctx, promptInputs(Brain.categories(ctx), dao.filed()),
                    purchaseInput(merchant, i.getLongExtra("cents", 0), LocalDate.now(), i.getStringExtra("account"), i.getStringExtra("note")))
                    ?: return "no answer"
                "${r.merchantType} | " + r.probs.entries.sortedByDescending { it.value }.joinToString { "${it.key} ${"%.2f".format(it.value)}" }
            }
            "check" -> BankSync.checkBank(ctx)  // like Settings > Check the bank now
            "sheet" -> Sheets.sync(ctx, if (i.getStringExtra("mode") == "preview") Sheets.Mode.PREVIEW else Sheets.Mode.MANUAL)
            "feed" -> {  // this month's bank transactions whose description contains q (raw, for diagnosing)
                val q = i.getStringExtra("q").orEmpty()
                BankSync.monthFeed(ctx, java.time.YearMonth.now()).first.filter { it.raw.contains(q, ignoreCase = true) }
                    .sortedBy { it.date }.joinToString(" | ") { "${it.date} ${it.cents} ${if (it.pending) "P" else "-"} ${it.category} ${it.id.take(6)}>${it.replaces?.take(6)} ${it.raw.take(40)}" }
            }
            "diff" -> {
                val ym = java.time.YearMonth.now(); val m = ym.toString()
                val (feed, available) = BankSync.monthFeed(ctx, ym)
                val r = reconcile(ym, available ?: return "no balance", feed, Brain.monthBalance(ctx, m) ?: return "no month",
                    dao.monthList(m), dao.unfiledBankList(m), dao.depositsIn(m), dao.lineList(m), LocalDate.now(), dao.transfersIn(m), BankSync.paymentsOnTheirWay(ctx, feed = feed), dao.aheadList(m), Savings.state(ctx, m))
                (listOf("bank ${r.bankNow} app ${r.appNow} gap ${r.gap} betweenMonths ${r.betweenMonths} feed ${feed.size}") +
                    r.diffs.map { "${it.kind} ${it.cents} ${it.label}" }).joinToString(" | ")
            }
            "undopay" -> { BankSync.undoCardPayment(ctx, i.getLongExtra("key", -1)); "undone" }
            "pay" -> {
                val cents = i.getLongExtra("cents", -1).takeIf { it > 0 } ?: return "missing cents"
                BankSync.applyPayment(ctx, cents); "recorded $cents"
            }
            else -> "unknown op"
        }
    }
}
