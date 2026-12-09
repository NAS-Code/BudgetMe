package com.budgetme

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// Saving for: buckets of money that stay in the checking account but are spoken for (a TV, a ring), over as many months
// as it takes. Money goes in through a Monthly line "Save: <name>": it counts against Total Surplus and the BudgetMe
// balance like a savings fund, but never leaves the bank, so the bank check knows how much is set aside. "Bought it"
// pays the purchase from the bucket: it's in no category, the surplus or the balance (that money came out when it was
// saved). What's left over comes back as income ("Left over from TV"); anything over is a Monthly line ("Over savings: TV").

data class Bucket(val name: String, val targetCents: Long)

const val SAVE_PREFIX = "Save: "
private const val LEFTOVER_PREFIX = "Left over from "
private const val OVER_PREFIX = "Over savings: "
fun isSaveLine(l: Line) = l.section == "fixed" && l.name.startsWith(SAVE_PREFIX)
fun bucketOf(l: Line) = l.name.removePrefix(SAVE_PREFIX).trim()
/** Lines that never touch the bank: Save lines and what a purchase from savings leaves. */
fun isSavingsLine(l: Line) = isSaveLine(l) || l.name.startsWith(LEFTOVER_PREFIX) || l.name.startsWith(OVER_PREFIX)
private fun same(a: String, b: String) = a.trim().equals(b.trim(), ignoreCase = true)

/** The bucket a Saving-for line belongs to ("Save: TV", "Left over from TV", "Over savings: TV" -> "TV"); null for other lines. */
fun bucketName(l: Line): String? = when {
    isSaveLine(l) -> bucketOf(l)
    l.name.startsWith(LEFTOVER_PREFIX) -> l.name.removePrefix(LEFTOVER_PREFIX).trim()
    l.name.startsWith(OVER_PREFIX) -> l.name.removePrefix(OVER_PREFIX).trim()
    else -> null
}

/**
 * What deleting a line from Plan deletes. A bucket's lines balance each other (Save lines took the money out, Left over
 * / Over savings settle it), so deleting one alone would leave the balance off:
 * - an ordinary line, or a Save line of a bucket still saving (that just takes the money back): only that line;
 * - a bucket that's done (Stop saving): all its lines together, as if it never happened;
 * - a bucket that paid for a purchase: nothing (null), since the purchase counts on those lines.
 */
fun linesToDelete(l: Line, savingsLines: List<Line>, open: List<String>, bought: Set<String>): List<Line>? {
    val name = bucketName(l) ?: return listOf(l)
    if (open.any { same(it, name) }) return listOf(l)
    if (bought.any { same(it, name) }) return null
    return savingsLines.filter { !it.deleted && bucketName(it)?.let { n -> same(n, name) } == true }.ifEmpty { listOf(l) }
}

/** What a bucket has: its Save lines' actuals, every month. */
fun savedIn(bucket: String, saveLines: List<Line>) = saveLines.filter { isSaveLine(it) && !it.deleted && same(bucketOf(it), bucket) }
    .sumOf { it.actualCents ?: 0L }

/** After buying: the line that squares it. Under what was saved: the rest back as income; over: the rest as a bill. */
fun settleLine(bucket: String, saved: Long, price: Long, month: String, sort: Int): Line? = when {
    saved > price -> Line(month = month, section = "income", name = LEFTOVER_PREFIX + bucket, estimateCents = null,
        actualCents = saved - price, sort = sort, inSurplus = true)
    price > saved -> Line(month = month, section = "fixed", name = OVER_PREFIX + bucket, estimateCents = null, actualCents = price - saved, sort = sort)
    else -> null
}

/**
 * For checking a month against the bank. setAside: what open buckets hold as of the month (the bank has it, BudgetMe
 * doesn't). before: what was put in before the month, for open buckets and ones bought this month (it's in the carry-over,
 * not the bank's starting balance). buys: this month's purchases paid from savings. names: open buckets with money.
 */
data class SavingsState(val setAside: Long = 0, val before: Long = 0, val buys: List<Txn> = emptyList(), val names: List<String> = emptyList())

fun savingsState(open: List<Bucket>, saveLines: List<Line>, buys: List<Txn>, month: String): SavingsState {
    val bought = buys.mapNotNull { it.tier?.removePrefix("saved:") }
    fun inBuckets(l: Line, names: List<String>) = names.any { same(it, bucketOf(l)) }
    val lines = saveLines.filter { isSaveLine(it) && !it.deleted }
    val setAside = lines.filter { it.month <= month && inBuckets(it, open.map { b -> b.name }) }.sumOf { it.actualCents ?: 0L }
    val before = lines.filter { it.month < month && inBuckets(it, open.map { b -> b.name } + bought) }.sumOf { it.actualCents ?: 0L }
    return SavingsState(setAside, before, buys, open.filter { b -> savedIn(b.name, lines.filter { it.month <= month }) > 0 }.map { it.name })
}

object Savings {
    // ponytail: buckets are a short list in prefs (name + target); what they hold lives in the Monthly lines.
    fun buckets(ctx: Context): List<Bucket> = runCatching {
        JSONArray(Brain.prefs(ctx).getString("buckets", "[]")).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
            .map { Bucket(it.getString("name"), it.getLong("target")) }
    }.getOrDefault(emptyList())
    private fun put(ctx: Context, list: List<Bucket>) = Brain.prefs(ctx).edit()
        .putString("buckets", JSONArray(list.map { JSONObject().put("name", it.name).put("target", it.targetCents) }).toString()).apply()

    fun add(ctx: Context, name: String, target: Long) {
        val n = name.trim().takeIf { it.isNotEmpty() } ?: return
        if (buckets(ctx).none { same(it.name, n) }) put(ctx, buckets(ctx) + Bucket(n, target))
    }
    /**
     * Rename and/or change the target. A rename moves every month's "Save: <old>" line to the new name (the sheet's rows
     * follow on the next sync, for the months it syncs). False if another bucket already has the name.
     */
    suspend fun edit(ctx: Context, old: String, name: String, target: Long): Boolean {
        val n = name.trim().takeIf { it.isNotEmpty() } ?: return false
        if (buckets(ctx).any { same(it.name, n) && !same(it.name, old) }) return false
        if (n != old) {
            val dao = AppDb.get(ctx).dao()
            for (l in dao.saveLines().filter { same(bucketOf(it), old) }) dao.save(l.copy(name = SAVE_PREFIX + n))
            Sheets.request(ctx)
        }
        put(ctx, buckets(ctx).map { if (same(it.name, old)) Bucket(n, target) else it }); return true
    }
    private fun drop(ctx: Context, name: String) = put(ctx, buckets(ctx).filter { !same(it.name, name) })

    /** Put money in (or take it back, negative): this month's "Save: <name>" line. */
    suspend fun putIn(ctx: Context, bucket: String, month: String, cents: Long) {
        val dao = AppDb.get(ctx).dao()
        val lines = dao.lineList(month)
        val l = lines.firstOrNull { isSaveLine(it) && same(bucketOf(it), bucket) }
            ?: Line(month = month, section = "fixed", name = SAVE_PREFIX + bucket, estimateCents = null, actualCents = null,
                sort = (lines.filter { it.section == "fixed" }.maxOfOrNull { it.sort } ?: 0) + 1)
        Brain.saveLine(ctx, l.copy(actualCents = ((l.actualCents ?: 0L) + cents).takeIf { it != 0L }))
    }

    /** The purchase is paid from the bucket; the bucket closes. txnId null: stop saving, everything comes back. */
    suspend fun bought(ctx: Context, bucket: String, txnId: Long?) {
        val dao = AppDb.get(ctx).dao()
        val saved = savedIn(bucket, dao.saveLines())
        val t = txnId?.let { dao.txn(it) }
        val month = t?.date?.take(7) ?: java.time.LocalDate.now().month()
        if (t != null) Brain.payFromSavings(ctx, t.id, bucket)
        settleLine(bucket, saved, t?.amountCents ?: 0L, month, (dao.lineList(month).maxOfOrNull { it.sort } ?: 0) + 1)
            ?.let { Brain.saveLine(ctx, it) }
        drop(ctx, bucket)
        Sheets.request(ctx)
    }

    /** Remove a bucket with nothing in it. */
    suspend fun remove(ctx: Context, bucket: String): Boolean {
        if (savedIn(bucket, AppDb.get(ctx).dao().saveLines()) != 0L) return false
        drop(ctx, bucket); return true
    }

    /** linesToDelete with this phone's buckets, lines and purchases. */
    suspend fun deletePlan(ctx: Context, l: Line): List<Line>? {
        val dao = AppDb.get(ctx).dao()
        return linesToDelete(l, dao.savingsLines(), buckets(ctx).map { it.name },
            dao.savedBuys().mapNotNull { it.tier?.removePrefix("saved:") }.toSet())
    }

    suspend fun state(ctx: Context, month: String): SavingsState {
        val dao = AppDb.get(ctx).dao()
        return savingsState(buckets(ctx), dao.saveLines(), dao.savedBuysIn(month), month)
    }
}
