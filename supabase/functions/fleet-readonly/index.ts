// Dedicated read-only analyst endpoint for OBD2 Pro Link (Supabase Edge Function, Deno).
// Separate from the master admin-lookup function:
//   - Allows ONLY GET (and OPTIONS for CORS); rejects all mutations.
//   - Checks header `x-readonly-key` against the READONLY_ANALYST_KEY secret (set in
//     Supabase -> Project Settings -> Edge Functions -> Secrets; never in GitHub or the app).
//   - Strips all PII: never selects or returns install_id, email, owner_name, full VIN,
//     purchase tokens, or order IDs.
//
// Usage:
//   GET /functions/v1/fleet-readonly                          -> list vehicles + latest health summary
//   GET /functions/v1/fleet-readonly?make=Subaru              -> filter vehicles by make / model
//   GET /functions/v1/fleet-readonly?vehicle_id=<uuid>        -> one vehicle's health reports & drive sessions
//   GET /functions/v1/fleet-readonly?dtc=P0171                -> recent sessions/vehicles matching a fault code
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);

const READONLY_KEY = Deno.env.get("READONLY_ANALYST_KEY") ?? "";
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const DTC_RE = /^[PCBU][0-9A-F]{4}$/i;

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, x-client-info, x-readonly-key",
};

const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { ...CORS, "Content-Type": "application/json", "Cache-Control": "no-store" },
  });

function sameKey(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

const PII_KEY_RE = /email|owner|name|install_id|phone|address|lat|lon|gps|token|order_id/i;
function stripPii(val: unknown): unknown {
  if (Array.isArray(val)) return val.map(stripPii);
  if (val && typeof val === "object") {
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
      if (PII_KEY_RE.test(k)) continue;
      out[k] = stripPii(v);
    }
    return out;
  }
  return val;
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "GET") return reply(405, { error: "GET only" });
  if (READONLY_KEY.length < 16) return reply(503, { error: "readonly analyst endpoint not configured" });

  if (!sameKey(req.headers.get("x-readonly-key") ?? "", READONLY_KEY)) {
    await new Promise((r) => setTimeout(r, 750));
    return reply(401, { error: "unauthorized" });
  }

  const url = new URL(req.url);
  const vehicleId = (url.searchParams.get("vehicle_id") ?? "").trim();
  const makeFilter = (url.searchParams.get("make") ?? "").trim();
  const modelFilter = (url.searchParams.get("model") ?? "").trim();
  const dtcFilter = (url.searchParams.get("dtc") ?? "").trim().toUpperCase();
  const limitRaw = Number(url.searchParams.get("limit") ?? "50");
  const limit = Number.isFinite(limitRaw) ? Math.max(1, Math.min(200, Math.round(limitRaw))) : 50;

  // 1. Single-vehicle deep summary (health reports + recent drives with signal stats & DTCs)
  if (vehicleId) {
    if (!UUID_RE.test(vehicleId)) return reply(400, { error: "invalid vehicle_id" });
    const [veh, reps, sess] = await Promise.all([
      supabase
        .from("vehicles")
        .select("id, vin_prefix, make, model, model_year, engine, fuel_type, obd_protocol, created_at")
        .eq("id", vehicleId)
        .maybeSingle(),
      supabase
        .from("vehicle_health_reports")
        .select("kind, bucket_tag, odometer_mi, status, dtcs, reasons, metrics, created_at")
        .eq("vehicle_id", vehicleId)
        .order("created_at", { ascending: false })
        .limit(limit),
      supabase
        .from("drive_sessions")
        .select("id, started_at, duration_s, odometer_band_k, sample_count, watch_mode, fault_mode, app_version, session_signal_stats(signal, n, min_val, max_val, avg_val), dtc_events(code, kind, seen_at)")
        .eq("vehicle_id", vehicleId)
        .order("started_at", { ascending: false })
        .limit(Math.min(limit, 50)),
    ]);
    if (!veh.data) return reply(404, { error: "vehicle not found" });
    return reply(200, {
      vehicle: veh.data,
      reports: stripPii(reps.data ?? []),
      sessions: stripPii(sess.data ?? []),
    });
  }

  // 2. DTC mining view across fleet (anonymized, no PII)
  if (dtcFilter) {
    if (!DTC_RE.test(dtcFilter)) return reply(400, { error: "invalid dtc code" });
    const { data, error } = await supabase
      .from("dtc_events")
      .select("code, kind, odometer_band_k, seen_at, vehicle_id, vehicles(vin_prefix, make, model, model_year, engine)")
      .eq("code", dtcFilter)
      .order("seen_at", { ascending: false })
      .limit(limit);
    if (error) return reply(500, { error: "dtc query failed" });
    return reply(200, { dtc: dtcFilter, count: (data ?? []).length, events: stripPii(data ?? []) });
  }

  // 3. Fleet overview list (optional make/model filter)
  let q = supabase
    .from("vehicles")
    .select("id, vin_prefix, make, model, model_year, engine, fuel_type, obd_protocol, created_at, vehicle_health_reports(kind, status, odometer_mi, dtcs, created_at)")
    .order("created_at", { ascending: false })
    .limit(limit);
  if (makeFilter) q = q.ilike("make", `%${makeFilter}%`);
  if (modelFilter) q = q.ilike("model", `%${modelFilter}%`);

  const { data, error } = await q;
  if (error) return reply(500, { error: "vehicles query failed" });

  const vehicles = (data ?? []).map((v: Record<string, unknown>) => {
    const reps = ((v.vehicle_health_reports as Record<string, unknown>[]) ?? [])
      .sort((a, b) => String(b.created_at).localeCompare(String(a.created_at)));
    const { vehicle_health_reports: _omit, ...rest } = v;
    return { ...rest, report_count: reps.length, latest: reps[0] ? stripPii(reps[0]) : null };
  });

  return reply(200, { count: vehicles.length, vehicles });
});
