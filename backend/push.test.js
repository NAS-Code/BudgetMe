// node --test   (keys generated here; Plaid, Google and Firebase replaced by stubs; nothing leaves the machine)
import { test } from "node:test";
import assert from "node:assert/strict";
import { verifyPlaidWebhook, registerDevice, sendPush, pushMessage, handlePlaidWebhook } from "./push.js";

const enc = new TextEncoder();
const b64url = b => Buffer.from(b).toString("base64url");
const sha256hex = async s => Buffer.from(await crypto.subtle.digest("SHA-256", enc.encode(s))).toString("hex");
const kv = (init = {}) => { const m = new Map(Object.entries(init)); return { m, get: async k => m.get(k) ?? null, put: async (k, v) => { m.set(k, v); } }; };

async function plaidSigner() {
  const pair = await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, ["sign", "verify"]);
  const jwk = { ...(await crypto.subtle.exportKey("jwk", pair.publicKey)), kid: "k1", alg: "ES256", use: "sig", created_at: 1, expired_at: null };
  const sign = async (raw, { iat = Math.floor(Date.now() / 1000), alg = "ES256", hash } = {}) => {
    const h = b64url(JSON.stringify({ alg, kid: "k1", typ: "JWT" }));
    const p = b64url(JSON.stringify({ iat, request_body_sha256: hash ?? await sha256hex(raw) }));
    const sig = await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, pair.privateKey, enc.encode(`${h}.${p}`));
    return `${h}.${p}.${b64url(sig)}`;
  };
  return { jwk, sign };
}

test("Plaid webhooks: genuine ones pass, anything else is rejected", async () => {
  const { jwk, sign } = await plaidSigner();
  let fetched = 0;
  const getKey = async kid => { fetched++; assert.equal(kid, "k1"); return jwk; };
  const raw = '{\n  "webhook_type": "TRANSACTIONS",\n  "webhook_code": "SYNC_UPDATES_AVAILABLE",\n  "item_id": "item_1"\n}';
  const body = await verifyPlaidWebhook(await sign(raw), raw, getKey);
  assert.equal(body.item_id, "item_1");
  await verifyPlaidWebhook(await sign(raw), raw, getKey);
  assert.equal(fetched, 1);  // Plaid's key is fetched once, then reused
  const no = p => assert.rejects(p, e => e.status === 401);
  await no(verifyPlaidWebhook(await sign(raw), raw.replace("item_1", "item_2"), getKey));      // body changed
  await no(verifyPlaidWebhook(await sign(raw, { iat: Math.floor(Date.now() / 1000) - 600 }), raw, getKey));  // too old
  await no(verifyPlaidWebhook(await sign(raw, { alg: "HS256" }), raw, getKey));               // wrong algorithm
  await no(verifyPlaidWebhook(null, raw, getKey));                                            // no signature
  const forged = (await sign(raw)).split("."); forged[2] = forged[2].slice(0, -4) + "AAAA";
  await no(verifyPlaidWebhook(forged.join("."), raw, getKey));                                // bad signature
});

test("devices: last 5 tokens kept, banks indexed to their owner", async () => {
  const env = { USERS: kv() };
  for (let i = 0; i < 7; i++) await registerDevice(env, "u1", `token-${"x".repeat(20)}-${i}`, ["item_1", "item_2"]);
  assert.equal(JSON.parse(env.USERS.m.get("push:u1")).length, 5);
  assert.equal(env.USERS.m.get("item:item_2"), "u1");
  await assert.rejects(registerDevice(env, "u1", "short", []), e => e.status === 400);
});

test("push messages carry no data beyond 'sync', wake Android and iPhone", () => {
  const m = pushMessage("tok", { type: "sync" }).message;
  assert.deepEqual(m.data, { type: "sync" });
  assert.equal(m.android.priority, "HIGH");
  assert.equal(m.apns.payload.aps["content-available"], 1);
});

async function serviceAccount() {
  const pair = await crypto.subtle.generateKey({ name: "RSASSA-PKCS1-v1_5", modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: "SHA-256" }, true, ["sign", "verify"]);
  const der = Buffer.from(await crypto.subtle.exportKey("pkcs8", pair.privateKey)).toString("base64");
  const pem = `-----BEGIN PRIVATE KEY-----\n${der.match(/.{1,64}/g).join("\n")}\n-----END PRIVATE KEY-----\n`;
  return { publicKey: pair.publicKey, json: JSON.stringify({ project_id: "demo-project", client_email: "push@demo-project.iam.gserviceaccount.com", private_key: pem }) };
}

test("sends through Firebase with a signed Google token; forgets uninstalled phones", async () => {
  const sa = await serviceAccount();
  const calls = [];
  globalThis.fetch = async (url, init) => {
    url = String(url); calls.push({ url, init });
    if (url === "https://oauth2.googleapis.com/token") {
      const [h, p, s] = new URLSearchParams(init.body).get("assertion").split(".");
      const ok = await crypto.subtle.verify("RSASSA-PKCS1-v1_5", sa.publicKey, Buffer.from(s, "base64url"), enc.encode(`${h}.${p}`));
      assert.ok(ok, "Google token request is signed by the service account");
      const claims = JSON.parse(Buffer.from(p, "base64url"));
      assert.equal(claims.scope, "https://www.googleapis.com/auth/firebase.messaging");
      return new Response(JSON.stringify({ access_token: "ya29.test", expires_in: 3600 }), { status: 200 });
    }
    assert.equal(url, "https://fcm.googleapis.com/v1/projects/demo-project/messages:send");
    assert.equal(init.headers.Authorization, "Bearer ya29.test");
    const token = JSON.parse(init.body).message.token;
    return token === "gone" ? new Response('{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}', { status: 404 })
      : new Response("{}", { status: 200 });
  };
  const env = { FCM_SERVICE_ACCOUNT: sa.json, USERS: kv({ "item:item_1": "u1", "push:u1": JSON.stringify(["phone", "gone"]) }) };
  const r = await handlePlaidWebhook(env, { webhook_type: "TRANSACTIONS", webhook_code: "SYNC_UPDATES_AVAILABLE", item_id: "item_1" });
  assert.equal(r.pushed, 1);
  assert.deepEqual(JSON.parse(env.USERS.m.get("push:u1")), ["phone"]);  // the uninstalled one is forgotten
  // other webhooks, and banks nobody owns, push nothing
  assert.equal((await handlePlaidWebhook(env, { webhook_type: "ITEM", webhook_code: "WEBHOOK_UPDATE_ACKNOWLEDGED", item_id: "item_1" })).pushed, 0);
  assert.equal((await handlePlaidWebhook(env, { webhook_type: "TRANSACTIONS", webhook_code: "SYNC_UPDATES_AVAILABLE", item_id: "nobody" })).pushed, 0);
  assert.deepEqual(await sendPush({ USERS: kv() }, ["x"], { type: "sync" }), { sent: 0, dead: [] });  // not set up yet: no-op
});
