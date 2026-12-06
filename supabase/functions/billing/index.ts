// Google Play purchase checking for OBD2 Pro Link.
//   POST { action: "status", install_id }                       -> what this install has + founder offer state
//   POST { action: "verify", install_id, product_id, purchase_token, kind } -> checks with Google, stores, returns status
//
// Secrets:
//   PLAY_SERVICE_ACCOUNT_JSON  service-account JSON with "View financial data" + "Manage orders" in Play Console
//   FOUNDER_END                ISO date the founder lifetime offer ends (default 2027-06-06)
//   FOUNDER_CAP                max founder lifetime buyers (default 1000)
// Never trust the app alone: a purchase counts only after Google confirms it and it belongs to this
// install (obfuscatedExternalAccountId set by the app at checkout).
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);
const PACKAGE = "com.dmitry.obd2prolink";
const FOUNDER_END = new Date(Deno.env.get("FOUNDER_END") || "2027-06-06T23:59:59-04:00");
const FOUNDER_CAP = Number(Deno.env.get("FOUNDER_CAP") || 1000);
const PRODUCTS: Record<string, { kind: "subs" | "inapp"; entitlement: "pro" | "ai_plus" }> = {
  pro: { kind: "subs", entitlement: "pro" },
  ai_addon: { kind: "subs", entitlement: "ai_plus" },
  founder_lifetime: { kind: "inapp", entitlement: "pro" },
};
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
};
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

// ---- Google OAuth for the service account (JWT bearer flow, RS256 via WebCrypto) ----
let cachedToken: { token: string; exp: number } | null = null;
let serviceAccountEmail = "";
const b64url = (data: ArrayBuffer | string) => {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : new Uint8Array(data);
  let s = "";
  bytes.forEach((b) => (s += String.fromCharCode(b)));
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
};
async function googleToken(): Promise<string> {
  if (cachedToken && cachedToken.exp > Date.now() + 60_000) return cachedToken.token;
  const sa = JSON.parse(Deno.env.get("PLAY_SERVICE_ACCOUNT_JSON") || "{}");
  if (!sa.client_email || !sa.private_key) throw new Error("PLAY_SERVICE_ACCOUNT_JSON not set");
  serviceAccountEmail = String(sa.client_email);
  const now = Math.floor(Date.now() / 1000);
  const header = b64url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = b64url(JSON.stringify({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/androidpublisher",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  }));
  const pem = String(sa.private_key).replace(/-----[^-]+-----/g, "").replace(/\s+/g, "");
  const der = Uint8Array.from(atob(pem), (c) => c.charCodeAt(0));
  const key = await crypto.subtle.importKey("pkcs8", der, { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]);
  const sig = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, new TextEncoder().encode(`${header}.${claims}`));
  const r = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion: `${header}.${claims}.${b64url(sig)}`,
    }),
  });
  const j = await r.json();
  if (!j.access_token) throw new Error("google auth failed: " + (j.error_description || j.error || r.status));
  cachedToken = { token: j.access_token, exp: Date.now() + (j.expires_in ?? 3600) * 1000 };
  return cachedToken.token;
}

async function play(path: string): Promise<{ status: number; body: Record<string, unknown> }> {
  const token = await googleToken();
  const r = await fetch(`https://androidpublisher.googleapis.com/androidpublisher/v3/applications/${PACKAGE}/${path}`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  return { status: r.status, body: await r.json().catch(() => ({})) };
}

// Google's error text (no secrets in it) so a failed check says why, e.g. missing Play permissions.
const googleMessage = (body: Record<string, unknown>) =>
  String((body.error as Record<string, unknown> | undefined)?.message ?? "").slice(0, 200);

async function founderState() {
  const { count } = await supabase.from("purchases").select("purchase_token", { count: "exact", head: true })
    .eq("product_id", "founder_lifetime");
  const sold = count ?? 0;
  return { sold, cap: FOUNDER_CAP, ends_at: FOUNDER_END.toISOString(),
    available: sold < FOUNDER_CAP && Date.now() < FOUNDER_END.getTime() };
}

async function status(installId: string) {
  const { data } = await supabase.from("purchases").select("product_id, entitlement, state, expires_at")
    .eq("install_id", installId);
  const now = Date.now();
  const active = (data ?? []).filter((p) =>
    ["SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD", "SUBSCRIPTION_STATE_CANCELED", "PURCHASED"].includes(p.state) &&
    (!p.expires_at || new Date(p.expires_at).getTime() > now));
  const has = (e: string) => active.find((p) => p.entitlement === e);
  const pro = has("pro");
  const ai = has("ai_plus");
  return {
    pro: !!pro,
    pro_source: pro ? pro.product_id : null,
    pro_expires_at: pro?.expires_at ?? null,
    ai_plus: !!ai,
    ai_expires_at: ai?.expires_at ?? null,
    founder: await founderState(),
  };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });
  let b: Record<string, unknown> = {};
  try { b = await req.json(); } catch { return reply(400, { error: "invalid JSON" }); }
  const installId = String(b.install_id ?? "");
  if (!UUID_RE.test(installId)) return reply(400, { error: "install_id" });

  if (b.action === "status") return reply(200, await status(installId));
  if (b.action !== "verify") return reply(400, { error: "action" });

  const productId = String(b.product_id ?? "");
  const token = String(b.purchase_token ?? "");
  const meta = PRODUCTS[productId];
  if (!meta || token.length < 20 || token.length > 4096) return reply(400, { error: "product or token" });

  let state = "";
  let expiresAt: string | null = null;
  let orderId: string | null = null;
  let accountId = "";
  let raw: Record<string, unknown> = {};
  try {
    if (meta.kind === "subs") {
      const r = await play(`purchases/subscriptionsv2/tokens/${encodeURIComponent(token)}`);
      if (r.status !== 200) return reply(402, { error: "not_valid", detail: r.status, message: googleMessage(r.body), account: serviceAccountEmail });
      raw = r.body;
      state = String(r.body.subscriptionState ?? "");
      orderId = (r.body.latestOrderId as string) ?? null;
      accountId = String((r.body.externalAccountIdentifiers as Record<string, string> | undefined)?.obfuscatedExternalAccountId ?? "");
      const items = (r.body.lineItems as Array<Record<string, unknown>>) ?? [];
      const item = items.find((i) => i.productId === productId) ?? items[0];
      if (!item || item.productId !== productId) return reply(402, { error: "product_mismatch" });
      expiresAt = (item.expiryTime as string) ?? null;
    } else {
      const r = await play(`purchases/products/${productId}/tokens/${encodeURIComponent(token)}`);
      if (r.status !== 200) return reply(402, { error: "not_valid", detail: r.status, message: googleMessage(r.body), account: serviceAccountEmail });
      raw = r.body;
      // purchaseState: 0 purchased, 1 canceled, 2 pending
      state = r.body.purchaseState === 0 ? "PURCHASED" : r.body.purchaseState === 2 ? "PENDING" : "CANCELED";
      orderId = (r.body.orderId as string) ?? null;
      accountId = String(r.body.obfuscatedExternalAccountId ?? "");
    }
  } catch (e) {
    console.error("play verify failed", String(e));
    return reply(503, { error: "verify_unavailable", message: String(e).slice(0, 200) });
  }
  // The purchase must belong to this install (set at checkout). Restores on a new phone send the
  // old install's id from the purchase, so allow re-linking only when the app passes it explicitly.
  if (accountId && accountId !== installId && b.relink !== true) {
    return reply(409, { error: "other_install", account_id: accountId });
  }

  await supabase.from("purchases").upsert({
    purchase_token: token, install_id: installId, product_id: productId, kind: meta.kind,
    entitlement: meta.entitlement, state, expires_at: expiresAt, order_id: orderId,
    verified_at: new Date().toISOString(), raw,
  });

  // Mirror the AI add-on into the table ask-ai reads.
  if (meta.entitlement === "ai_plus") {
    const active = ["SUBSCRIPTION_STATE_ACTIVE", "SUBSCRIPTION_STATE_IN_GRACE_PERIOD", "SUBSCRIPTION_STATE_CANCELED"].includes(state);
    if (active) {
      await supabase.from("ai_entitlements").upsert({
        install_id: installId, plan: "ai_plus", expires_at: expiresAt, source: "play", note: orderId,
      });
    } else {
      await supabase.from("ai_entitlements").delete().eq("install_id", installId).eq("source", "play");
    }
  }
  return reply(200, await status(installId));
});
