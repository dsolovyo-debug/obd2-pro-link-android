// Crowdsourced Vehicle Controls outcome logger (Supabase Edge Function, Deno).
// Records anonymous auto-detected ECU response outcomes (positive vs. NRC) and optional
// user Worked / Didn't work feedback for experimental Vehicle Controls.
// Requires opt-in telemetry consent (consent_version + consented_at), cuts VIN to 11 chars,
// rate-limits per install, and stores zero PII.
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);

const MAX_PER_HOUR = 60;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const VIN_RE = /^[A-HJ-NPR-Z0-9]{11,17}$/;
const NRC_RE = /^[0-9A-F]{2}$/;
const OUTCOMES = ["positive", "nrc_security", "nrc_unsupported", "nrc_conditions", "no_data", "error", "unknown"];
const FEEDBACKS = ["worked", "did_not_work", "unsure"];

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
};

type Json = Record<string, unknown>;
const str = (v: unknown, max = 64) =>
  typeof v === "string" && v.trim() ? v.trim().slice(0, max) : null;
const num = (v: unknown) =>
  typeof v === "number" && Number.isFinite(v) ? v : null;
const reply = (status: number, body: Json) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { ...CORS, "Content-Type": "application/json" },
  });

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });

  let p: Json;
  try {
    p = await req.json();
  } catch {
    return reply(400, { error: "invalid JSON" });
  }

  const installId = str(p.install_id, 36);
  const consentVersion = str(p.consent_version, 32);
  const consentedAt = str(p.consented_at, 40);
  if (!installId || !UUID_RE.test(installId)) return reply(400, { error: "install_id" });
  if (!consentVersion || !consentedAt) return reply(403, { error: "no consent recorded" });

  const featureId = str(p.feature_id, 64);
  const autoOutcome = str(p.auto_outcome, 24) ?? "unknown";
  if (!featureId) return reply(400, { error: "feature_id" });
  if (!OUTCOMES.includes(autoOutcome)) return reply(400, { error: "auto_outcome" });

  const userFeedbackRaw = str(p.user_feedback, 20);
  const userFeedback = userFeedbackRaw && FEEDBACKS.includes(userFeedbackRaw) ? userFeedbackRaw : null;

  const nrcRaw = (str(p.nrc_hex, 2) ?? "").toUpperCase();
  const nrcHex = NRC_RE.test(nrcRaw) ? nrcRaw : null;

  const hourAgo = new Date(Date.now() - 3600_000).toISOString();
  const { count } = await supabase
    .from("vehicle_control_outcomes")
    .select("id", { count: "exact", head: true })
    .eq("install_id", installId)
    .gte("created_at", hourAgo);
  if ((count ?? 0) >= MAX_PER_HOUR) return reply(429, { error: "rate limited" });

  // Ensure install row exists so FK & cascade delete work even if user hasn't uploaded a full drive yet.
  const appVersion = str(p.app_version, 32);
  const { error: instErr } = await supabase.from("installs").upsert({
    install_id: installId,
    last_seen_at: new Date().toISOString(),
    app_version: appVersion,
    platform: "android",
    consent_version: consentVersion,
    consented_at: consentedAt,
  });
  if (instErr) return reply(500, { error: "install" });

  const rawVin = (str(p.vin, 17) ?? "").toUpperCase();
  const vinPrefix = VIN_RE.test(rawVin) ? rawVin.slice(0, 11) : null;
  const year = num(p.model_year);

  const { error: insErr } = await supabase.from("vehicle_control_outcomes").insert({
    install_id: installId,
    vin_prefix: vinPrefix,
    make: str(p.make, 40),
    model: str(p.model, 64),
    model_year: year && year >= 1980 && year <= 2100 ? Math.round(year) : null,
    feature_id: featureId,
    ecu_header: str(p.ecu_header, 12),
    auto_outcome: autoOutcome,
    nrc_hex: nrcHex,
    user_feedback: userFeedback,
    app_version: appVersion,
  });
  if (insErr) return reply(500, { error: "insert failed" });

  return reply(200, { ok: true, feature_id: featureId, auto_outcome: autoOutcome });
});
