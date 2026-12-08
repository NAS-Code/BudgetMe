import { test } from "node:test";
import assert from "node:assert/strict";
import { allow, LIMITS } from "./ratelimit.js";

const kv = () => { const m = new Map(); return { USERS: { get: async k => m.get(k) ?? null, put: async (k, v) => void m.set(k, v) } }; };
const t0 = Date.UTC(2026, 11, 8, 15, 0, 0);

test("a second check right away waits for the gap", async () => {
  const env = kv();
  assert.equal(await allow(env, "u1", "/refresh", t0), null);
  assert.match(await allow(env, "u1", "/refresh", t0 + 30_000), /again in 90 seconds/);
  assert.equal(await allow(env, "u1", "/refresh", t0 + 120_000), null);
  assert.equal(await allow(env, "u2", "/refresh", t0 + 1_000), null);  // per user
});

test("the daily limit, and it resets the next (UTC) day", async () => {
  const env = kv();
  let t = t0;
  for (let i = 0; i < LIMITS["/refresh"].day; i++, t += 121_000) assert.equal(await allow(env, "u1", "/refresh", t), null);
  assert.match(await allow(env, "u1", "/refresh", t), /today's limit of 10/);
  assert.equal(await allow(env, "u1", "/refresh", Date.UTC(2026, 11, 9, 0, 1)), null);
});

test("routes that don't reach Plaid aren't limited", async () => {
  const env = kv();
  assert.equal(await allow(env, "u1", "/categorize", t0), null);
  assert.equal(await allow(env, "u1", "/categorize", t0), null);
});
