// "Ask AI" for OBD2 Pro Link: answers a user's question about their car using the readings the app
// sends with it. The Gemini API key stays here as a function secret (GEMINI_API_KEY), never in the app.
//
// Limits (all overridable with function secrets):
//   free plan     AI_FREE_PER_DAY (3)  and AI_FREE_PER_MONTH (20)
//   AI add-on     AI_PLUS_PER_DAY (20) and AI_PLUS_PER_MONTH (150)
//   whole app     AI_GLOBAL_PER_DAY (18): keeps the project under Gemini's free-tier daily quota.
//                 Raise it once billing is turned on for the Gemini project.
// Privacy: VIN, email, names and location fields are stripped before anything goes to Google.
// The question text is not stored.
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);
const env = (k: string, d: number) => {
  const v = Number(Deno.env.get(k));
  return Number.isFinite(v) && v > 0 ? v : d;
};
const GEMINI_API_KEY = Deno.env.get("GEMINI_API_KEY") ?? "";
const MODEL = Deno.env.get("GEMINI_MODEL") || "gemini-flash-lite-latest";
const LIMITS = {
  free: { day: env("AI_FREE_PER_DAY", 3), month: env("AI_FREE_PER_MONTH", 20) },
  ai_plus: { day: env("AI_PLUS_PER_DAY", 20), month: env("AI_PLUS_PER_MONTH", 150) },
};
const GLOBAL_PER_DAY = env("AI_GLOBAL_PER_DAY", 18);
const MAX_QUESTION = 500;
const MAX_CONTEXT = 9000;

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
};
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

const SYSTEM = `You are the built-in assistant of OBD2 Pro Link, a car diagnostics app.
The user is a car owner, usually not a mechanic. You receive their question plus a JSON snapshot of
live readings and fault codes the app just read from their car through an OBD2 adapter.

Rules:
- Base answers on the readings provided. Say plainly when a reading is missing ("--" or null) or when
  the data can't answer the question. Never invent values.
- Explain in plain language what readings mean and whether they look normal for this kind of car.
- Units: temperatures in °F, speeds in mph, pressures in psi unless the data says otherwise.
- Be concise: a short direct answer first, then at most a few bullet points. No more than about 200 words.
- Safety first: if anything suggests a risk (overheating, oil pressure, brake, steering, high-voltage
  battery or isolation faults, flashing check-engine light, severe misfire), tell them to stop driving
  safely and get the car checked.
- You are not a mechanic and can't see the car. For repairs, suggest what to ask a mechanic about.
  Never tell users to clear codes to hide a problem, disable safety systems or tamper with emissions equipment.
- If the question isn't about their car or driving, briefly say you can only help with car questions.`;

// Drop anything that could identify the person or the exact car before it leaves for Google.
const BLOCKED_KEY = /vin|email|owner|name|phone|lat|lon|gps|location|address|install|session|serial|plate/i;
function scrub(v: unknown, depth = 0): unknown {
  if (depth > 6) return undefined;
  if (Array.isArray(v)) return v.slice(0, 60).map((x) => scrub(x, depth + 1));
  if (v && typeof v === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, val] of Object.entries(v as Record<string, unknown>)) {
      if (BLOCKED_KEY.test(k) && k !== "vehicleModel") continue;
      const s = scrub(val, depth + 1);
      if (s !== undefined && s !== null && s !== "") out[k.slice(0, 48)] = s;
    }
    return out;
  }
  if (typeof v === "string") return v.slice(0, 120);
  if (typeof v === "number" || typeof v === "boolean") return v;
  return undefined;
}

// Per-user counts include only answered questions; the whole-app count includes every call to Google.
async function countSince(installId: string | null, sinceIso: string): Promise<number> {
  let q = supabase.from("ai_usage").select("id", { count: "exact", head: true }).gte("created_at", sinceIso);
  if (installId) q = q.eq("install_id", installId).eq("ok", true);
  const { count } = await q;
  return count ?? 0;
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });
  let body: Record<string, unknown> = {};
  try { body = await req.json(); } catch { return reply(400, { error: "invalid JSON" }); }

  const installId = String(body.install_id ?? "");
  if (!UUID_RE.test(installId)) return reply(400, { error: "install_id" });
  if (body.ai_consent !== true) return reply(403, { error: "ai_consent required" });

  // Plan and remaining quota.
  const { data: ent } = await supabase.from("ai_entitlements")
    .select("plan, expires_at").eq("install_id", installId).maybeSingle();
  const plan = ent && (!ent.expires_at || new Date(ent.expires_at) > new Date()) ? "ai_plus" : "free";
  const lim = LIMITS[plan];
  const now = new Date();
  const dayStart = new Date(now.getTime() - 24 * 3600_000).toISOString();
  const monthStart = new Date(now.getTime() - 30 * 24 * 3600_000).toISOString();
  const [usedDay, usedMonth] = await Promise.all([countSince(installId, dayStart), countSince(installId, monthStart)]);
  const quota = { plan, day_limit: lim.day, month_limit: lim.month, used_day: usedDay, used_month: usedMonth };

  if (body.quota_only === true) return reply(200, { quota });
  if (usedDay >= lim.day) return reply(429, { error: "daily_limit", quota });
  if (usedMonth >= lim.month) return reply(429, { error: "monthly_limit", quota });

  // Whole-app daily cap (Gemini free tier is a small per-project daily quota), counted since midnight Pacific.
  const pacificMidnight = new Date(new Date(now.toLocaleString("en-US", { timeZone: "America/Los_Angeles" })).setHours(0, 0, 0, 0));
  const offsetMs = now.getTime() - new Date(now.toLocaleString("en-US", { timeZone: "America/Los_Angeles" })).getTime();
  const globalSince = new Date(pacificMidnight.getTime() + offsetMs).toISOString();
  if ((await countSince(null, globalSince)) >= GLOBAL_PER_DAY) {
    return reply(503, { error: "busy", message: "The AI assistant has reached today's limit. Try again tomorrow.", quota });
  }
  if (!GEMINI_API_KEY) return reply(503, { error: "not_configured", quota });

  const question = String(body.question ?? "").trim().slice(0, MAX_QUESTION);
  if (question.length < 3) return reply(400, { error: "question" });
  let context = JSON.stringify(scrub(body.context ?? {}));
  if (context.length > MAX_CONTEXT) context = context.slice(0, MAX_CONTEXT) + "…(truncated)";

  const prompt = `Car readings (JSON, just read from the car):\n${context}\n\nUser question: ${question}`;
  let answer = "";
  let tokensIn: number | null = null;
  let tokensOut: number | null = null;
  let ok = false;
  let detail = "";
  try {
    const r = await fetch(`https://generativelanguage.googleapis.com/v1beta/models/${MODEL}:generateContent`, {
      method: "POST",
      headers: { "Content-Type": "application/json", "x-goog-api-key": GEMINI_API_KEY },
      body: JSON.stringify({
        systemInstruction: { parts: [{ text: SYSTEM }] },
        contents: [{ role: "user", parts: [{ text: prompt }] }],
        generationConfig: { temperature: 0.3, maxOutputTokens: 700 },
      }),
    });
    const j = await r.json();
    tokensIn = j?.usageMetadata?.promptTokenCount ?? null;
    tokensOut = j?.usageMetadata?.candidatesTokenCount ?? null;
    answer = (j?.candidates?.[0]?.content?.parts ?? [])
      .map((p: { text?: string }) => p.text ?? "").join("").trim();
    ok = r.ok && answer.length > 0;
    if (r.status === 429) {
      await supabase.from("ai_usage").insert({ install_id: installId, plan, model: MODEL, ok: false });
      return reply(503, { error: "busy", message: "The AI assistant is busy right now. Try again in a minute.", quota });
    }
    if (!ok) {
      // Google's error status/message (no secrets in it) helps tell a bad model name from a disabled API.
      detail = `${r.status} ${j?.error?.status ?? ""} ${String(j?.error?.message ?? j?.candidates?.[0]?.finishReason ?? "").slice(0, 200)}`.trim();
      console.error("gemini error", detail);
    }
  } catch (e) {
    console.error("gemini fetch failed", String(e));
  }

  await supabase.from("ai_usage").insert({
    install_id: installId, plan, model: MODEL, tokens_in: tokensIn, tokens_out: tokensOut, ok,
  });
  if (!ok) return reply(502, { error: "ai_failed", message: "The AI assistant couldn't answer. Try again.", detail, quota });

  quota.used_day += 1;
  quota.used_month += 1;
  return reply(200, { answer, model: MODEL, quota });
});
