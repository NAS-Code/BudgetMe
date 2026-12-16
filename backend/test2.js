// Test 2 (docs/ROADMAP.md, iPhone): how often do banks tolerate scheduled checks with no purchase behind them?
// Runs on the 5-minute cron. Asks Plaid to check each bank every 30, then 15 and 10 minutes, a day at each, then every 5
// minutes for a week (a block may take days to build up), and stops a bank at its first error.
// Off unless the KV key "test2" holds { "user": "<Google id>" }; results build up in that key
// (times and error codes only). Delete the key to stop. Free on Plaid's Trial, but refreshes are billed per call on a
// paid plan: don't run it there without doing the math (about 2,300 calls per bank).
// ponytail: one user, one KV row; delete this file and the cron once the question is answered.

export const STEPS = [30, 15, 10, 5, 5, 5, 5, 5, 5, 5];  // minutes between checks, one entry per day
const DAY = 86400_000, MIN = 60_000;

/** One cron tick. items: [{ id, institution, token }]; plaid(path, body) calls Plaid. Returns the new state. */
export async function tick(state, items, plaid, now) {
  const s = { ...state, start: state.start ?? now, banks: state.banks ?? {} };
  const step = STEPS[Math.floor((now - s.start) / DAY)];
  for (const i of items) {
    const b = s.banks[i.id] ??= { bank: i.institution, steps: {} };
    if (b.stopped) continue;
    try {
      // /transactions/refresh only queues a check; whether the bank answered shows up here
      const r = await plaid("/item/get", { access_token: i.token }), t = r.status?.transactions ?? {};
      const ok = Date.parse(t.last_successful_update ?? 0), failed = Date.parse(t.last_failed_update ?? 0);
      if (b.waiting && ok >= b.last) { b.steps[b.step].lags.push(Math.round((ok - b.last) / 1000)); b.waiting = false; }
      if (r.item.error) throw Object.assign(new Error(), { code: r.item.error.error_code });
      if (failed >= s.start) throw Object.assign(new Error(), { code: "BANK_CHECK_FAILED" });
      if (!step) { b.stopped = { at: now, why: "finished" }; continue; }
      if (b.last && now - b.last < step * MIN - MIN / 2) continue;  // half a minute of slack: cron isn't exact
      await plaid("/transactions/refresh", { access_token: i.token });
      (b.steps[step] ??= { asked: 0, lags: [] }).asked++;  // lags: seconds until the bank answered; fewer than asked = skipped
      b.step = step; b.last = now; b.waiting = true;
    } catch (e) {
      b.stopped = { at: now, every: step ?? STEPS.at(-1), why: e.code ?? e.message };
    }
  }
  s.done = Object.values(s.banks).every(b => b.stopped);
  return s;
}

export async function runTest2(env, load, plaid, now) {
  const state = JSON.parse((await env.USERS.get("test2")) ?? "null");
  if (!state?.user || state.done) return;
  const next = await tick(state, await load(env, state.user), (path, body) => plaid(env, path, body), now);
  await env.USERS.put("test2", JSON.stringify(next));
}
