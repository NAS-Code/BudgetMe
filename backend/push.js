// Push: Plaid tells us a bank has new data (webhook), we tell that user's phones "sync now" (Firebase Cloud Messaging).
// The push carries no financial data; the phone syncs through /sync as usual. FCM also reaches iPhones (through APNs),
// so the iPhone version reuses this. Stored: "push:<user>" (the user's device tokens) and "item:<item id>" (whose bank).

const b64urlToBytes = s => Uint8Array.from(atob(s.replace(/-/g, "+").replace(/_/g, "/") + "===".slice((s.length + 3) % 4)), c => c.charCodeAt(0));
const bytesToB64url = b => btoa(String.fromCharCode(...new Uint8Array(b))).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
const strToB64url = s => bytesToB64url(new TextEncoder().encode(s));
const hex = b => [...new Uint8Array(b)].map(x => x.toString(16).padStart(2, "0")).join("");
const sameText = (a, b) => { if (a.length !== b.length) return false; let d = 0; for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i); return d === 0; };

const plaidKeys = new Map();  // Plaid's signing keys by kid, for this instance's lifetime

/**
 * Plaid's webhook check (plaid.com/docs/api/webhooks/webhook-verification): the Plaid-Verification header is an ES256 JWT;
 * its key comes from /webhook_verification_key/get (getKey); the payload's request_body_sha256 must match the raw body,
 * and it must be under 5 minutes old. Returns the parsed body, or throws a 401.
 */
export async function verifyPlaidWebhook(jwt, raw, getKey, nowSec = Math.floor(Date.now() / 1000)) {
  const no = why => Object.assign(new Error(`webhook rejected: ${why}`), { status: 401 });
  const [h, p, s] = (jwt ?? "").split(".");
  if (!h || !p || !s) throw no("no signature");
  const header = JSON.parse(new TextDecoder().decode(b64urlToBytes(h)));
  if (header.alg !== "ES256" || !header.kid) throw no("algorithm");
  let jwk = plaidKeys.get(header.kid);
  if (!jwk) { jwk = await getKey(header.kid); plaidKeys.set(header.kid, jwk); }
  if (jwk.expired_at) throw no("expired key");
  const key = await crypto.subtle.importKey("jwk", { kty: jwk.kty, crv: jwk.crv, x: jwk.x, y: jwk.y }, { name: "ECDSA", namedCurve: "P-256" }, false, ["verify"]);
  const ok = await crypto.subtle.verify({ name: "ECDSA", hash: "SHA-256" }, key, b64urlToBytes(s), new TextEncoder().encode(`${h}.${p}`));
  if (!ok) throw no("signature");
  const claims = JSON.parse(new TextDecoder().decode(b64urlToBytes(p)));
  if (!(nowSec - claims.iat <= 300)) throw no("too old");
  const bodyHash = hex(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(raw)));
  if (!sameText(bodyHash, String(claims.request_body_sha256 ?? ""))) throw no("body changed");
  return JSON.parse(raw);
}

// ---------- devices ----------

/** Remembers a phone's push token for the user (last 5) and which bank connections are theirs. */
export async function registerDevice(env, user, token, itemIds) {
  if (typeof token !== "string" || token.length < 20 || token.length > 4096) throw Object.assign(new Error("bad push token"), { status: 400 });
  const tokens = JSON.parse((await env.USERS.get("push:" + user)) ?? "[]").filter(t => t !== token);
  tokens.push(token);
  await env.USERS.put("push:" + user, JSON.stringify(tokens.slice(-5)));
  for (const id of itemIds) if ((await env.USERS.get("item:" + id)) !== user) await env.USERS.put("item:" + id, user);
  return { devices: Math.min(tokens.length, 5) };
}

// ---------- Firebase Cloud Messaging (HTTP v1), signed with the service account in the FCM_SERVICE_ACCOUNT secret ----------

let fcmAuth = null;  // { token, exp }
async function fcmAccessToken(env, now = Date.now()) {
  if (fcmAuth && fcmAuth.exp > now + 60_000) return fcmAuth.token;
  const sa = JSON.parse(env.FCM_SERVICE_ACCOUNT);
  const iat = Math.floor(now / 1000);
  const unsigned = strToB64url(JSON.stringify({ alg: "RS256", typ: "JWT" })) + "." + strToB64url(JSON.stringify({
    iss: sa.client_email, scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token", iat, exp: iat + 3600,
  }));
  const der = b64urlToBytes(sa.private_key.replace(/-----[^-]+-----/g, "").replace(/\s+/g, "").replace(/\+/g, "-").replace(/\//g, "_"));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(unsigned));
  const r = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({ grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer", assertion: `${unsigned}.${bytesToB64url(sig)}` }),
  });
  const data = await r.json();
  if (!r.ok) throw new Error(`Google token: ${data.error ?? r.status}`);
  fcmAuth = { token: data.access_token, exp: now + data.expires_in * 1000 };
  return fcmAuth.token;
}

/** A data-only message: wakes the Android app (high priority) or, later, the iPhone app (background push). */
export const pushMessage = (token, data) => ({
  message: {
    token, data,
    android: { priority: "HIGH" },
    apns: { headers: { "apns-push-type": "background", "apns-priority": "5" }, payload: { aps: { "content-available": 1 } } },
  },
});

/** Sends to each token; returns the tokens Firebase says are gone (app uninstalled), to forget. */
export async function sendPush(env, tokens, data) {
  if (!tokens.length || !env.FCM_SERVICE_ACCOUNT) return { sent: 0, dead: [] };
  const project = JSON.parse(env.FCM_SERVICE_ACCOUNT).project_id;
  const auth = await fcmAccessToken(env);
  let sent = 0; const dead = [];
  for (const token of tokens) {
    const r = await fetch(`https://fcm.googleapis.com/v1/projects/${project}/messages:send`, {
      method: "POST", headers: { Authorization: `Bearer ${auth}`, "Content-Type": "application/json" }, body: JSON.stringify(pushMessage(token, data)),
    });
    if (r.ok) sent++;
    else if (r.status === 404 || (await r.text()).includes("UNREGISTERED")) dead.push(token);
  }
  return { sent, dead };
}

/** What a verified Plaid webhook means for the phone: new transactions or a bank problem -> "sync now". */
export async function handlePlaidWebhook(env, body) {
  const syncs = body.webhook_type === "TRANSACTIONS" && ["SYNC_UPDATES_AVAILABLE", "DEFAULT_UPDATE", "TRANSACTIONS_REMOVED"].includes(body.webhook_code);
  const problem = body.webhook_type === "ITEM" && ["ERROR", "PENDING_EXPIRATION", "PENDING_DISCONNECT", "LOGIN_REPAIRED"].includes(body.webhook_code);
  if (!syncs && !problem) return { pushed: 0 };
  const user = await env.USERS.get("item:" + body.item_id);
  if (!user) return { pushed: 0 };
  const tokens = JSON.parse((await env.USERS.get("push:" + user)) ?? "[]");
  const { sent, dead } = await sendPush(env, tokens, { type: "sync" });
  if (dead.length) await env.USERS.put("push:" + user, JSON.stringify(tokens.filter(t => !dead.includes(t))));
  return { pushed: sent };
}
