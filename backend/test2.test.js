import { test } from "node:test";
import assert from "node:assert/strict";
import { tick, runTest2 } from "./test2.js";

const MIN = 60_000, T0 = Date.parse("2026-01-01T00:00:00Z");
const iso = t => new Date(t).toISOString();

// A fake Plaid: each bank answers 60 s after a refresh, unless `fail` says otherwise.
function bank(fail = () => null) {
  const last = {}, calls = [];
  let now = T0;
  const plaid = async (path, { access_token: a }) => {
    if (path === "/transactions/refresh") {
      const f = fail(a, now, calls.filter(c => c.a === a).length);
      if (f?.throws) throw Object.assign(new Error(), { code: f.throws });
      calls.push({ a, now }); last[a] = { ok: f ? last[a]?.ok : now + MIN, bad: f ? now + MIN : null };
      return {};
    }
    return { item: { error: null }, status: { transactions: {
      last_successful_update: last[a]?.ok ? iso(last[a].ok) : null,
      last_failed_update: iso(last[a]?.bad ?? T0 - 86400_000) } } };  // an old failure, from before the test
  };
  return { calls, async run(days, items) {
    let s = { user: "u" };
    for (now = T0; now <= T0 + days * 86400_000 && !s.done; now += 5 * MIN) s = await tick(s, items, plaid, now);
    return s;
  } };
}
const A = { id: "a", institution: "Bank A", token: "A" }, B = { id: "b", institution: "Bank B", token: "B" };

test("a day at each of 30, 15 and 10 minutes, a week at 5, then finished", async () => {
  const s = await bank().run(11, [A]), a = s.banks.a;
  assert.deepEqual(Object.fromEntries(Object.entries(a.steps).map(([k, v]) => [k, v.asked])), { 30: 48, 15: 96, 10: 144, 5: 2016 });
  assert.equal(a.steps[5].lags.length, 2016);
  assert.equal(a.steps[30].lags[0], 60);
  assert.equal(a.stopped.why, "finished");
  assert.equal(s.done, true);
});

test("a bank that fails a check stops; the other carries on", async () => {
  const p = bank((a, now) => a === "A" && now >= T0 + 1.5 * 86400_000 ? { failed: true } : null);
  const s = await p.run(11, [A, B]);
  assert.equal(s.banks.a.stopped.why, "BANK_CHECK_FAILED");
  assert.equal(s.banks.a.stopped.every, 15);
  assert.equal(p.calls.filter(c => c.a === "A" && c.now >= T0 + 1.5 * 86400_000).length, 1);  // not asked again
  assert.equal(s.banks.b.stopped.why, "finished");
});

test("a refused refresh stops at once", async () => {
  const s = await bank((a, now, n) => n === 3 ? { throws: "INSTITUTION_RATE_LIMIT" } : null).run(1, [A]);
  assert.deepEqual([s.banks.a.stopped.why, s.banks.a.stopped.every, s.banks.a.steps[30].asked], ["INSTITUTION_RATE_LIMIT", 30, 3]);
});

test("off without the key, and once done", async () => {
  const boom = () => { throw new Error("should not run"); };
  for (const v of [null, '{"user":"u","done":true}']) await runTest2({ USERS: { get: async () => v, put: boom } }, boom, boom, T0);
});
