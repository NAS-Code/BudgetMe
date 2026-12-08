// Per-user limits on the routes that reach Plaid, so nobody can run up a paid plan's bill by tapping a button over and over.
// gap: seconds between calls; day: calls per day (UTC). Counted in KV (one small row per user and route).
// ponytail: KV is eventually consistent, so two calls in the same instant can both get through; fine as a cost guard.
// /sync is also the phone's own background sync (every 15 min and after alerts), so its limits leave room for that.
export const LIMITS = {
  "/refresh": { gap: 120, day: 10, what: "check the bank" },        // Settings > Check the bank now
  "/transactions": { gap: 60, day: 30, what: "read the month from the bank" }, // Plan > Check bank (What's different)
  "/sync": { gap: 30, day: 300, what: "sync" },                    // Sync now, plus the background syncs
};

/** Null when the call may go ahead (and it's counted); otherwise the message for the phone (HTTP 429). */
export async function allow(env, user, path, now = Date.now()) {
  const l = LIMITS[path];
  if (!l) return null;
  const key = `rl:${user}:${path}`;
  const s = JSON.parse((await env.USERS.get(key)) ?? "{}");
  const day = new Date(now).toISOString().slice(0, 10);
  const count = s.day === day ? s.count : 0;
  const wait = s.last ? Math.ceil((l.gap * 1000 - (now - s.last)) / 1000) : 0;
  if (wait > 0) return `You can ${l.what} again in ${wait} second${wait === 1 ? "" : "s"}.`;
  if (count >= l.day) return `You've reached today's limit of ${l.day} (to ${l.what}). It resets at midnight UTC.`;
  await env.USERS.put(key, JSON.stringify({ last: now, day, count: count + 1 }), { expirationTtl: 2 * 86400 });
  return null;
}
