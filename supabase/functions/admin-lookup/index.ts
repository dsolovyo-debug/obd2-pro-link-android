// Owner-only fleet lookup for the app's Master Admin mode.
//   POST {}                      -> list of all vehicles with their latest status
//   POST { vehicle_id }          -> that vehicle's full report history and recent sessions
// Requires header x-admin-key matching the ADMIN_KEY function secret (set in the Supabase
// dashboard: Edge Functions -> Secrets). If the secret is not set, the function refuses everything.
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);
const ADMIN_KEY = Deno.env.get("ADMIN_KEY") ?? "";
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info, x-admin-key",
};
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

function sameKey(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });
  if (ADMIN_KEY.length < 16) return reply(503, { error: "admin lookup not configured" });
  if (!sameKey(req.headers.get("x-admin-key") ?? "", ADMIN_KEY)) {
    await new Promise((r) => setTimeout(r, 750)); // slow down guessing
    return reply(401, { error: "unauthorized" });
  }
  let body: Record<string, unknown> = {};
  try { body = await req.json(); } catch { /* empty */ }
  const vehicleId = body.vehicle_id ? String(body.vehicle_id) : null;

  if (!vehicleId) {
    const { data, error } = await supabase.from("vehicles")
      .select("id, vin_prefix, make, model, model_year, engine, created_at, " +
        "vehicle_health_reports(status, odometer_mi, created_at), drive_sessions(started_at, odometer_band_k)")
      .order("created_at", { ascending: false })
      .limit(500);
    if (error) return reply(500, { error: "vehicles" });
    const list = (data ?? []).map((v: Record<string, unknown>) => {
      const reps = ((v.vehicle_health_reports as Record<string, unknown>[]) ?? [])
        .sort((a, b) => String(b.created_at).localeCompare(String(a.created_at)));
      const drives = ((v.drive_sessions as Record<string, unknown>[]) ?? [])
        .sort((a, b) => String(b.started_at).localeCompare(String(a.started_at)));
      const { vehicle_health_reports: _omit, drive_sessions: _omit2, ...rest } = v;
      return {
        ...rest, report_count: reps.length, latest: reps[0] ?? null,
        drive_count: drives.length, last_drive_at: drives[0]?.started_at ?? null,
        odometer_band_k: drives.find((d) => d.odometer_band_k != null)?.odometer_band_k ?? null,
      };
    });
    return reply(200, { vehicles: list });
  }

  if (!UUID_RE.test(vehicleId)) return reply(400, { error: "vehicle_id" });
  const [veh, reps, sess] = await Promise.all([
    supabase.from("vehicles").select("id, vin_prefix, make, model, model_year, engine, fuel_type, obd_protocol")
      .eq("id", vehicleId).maybeSingle(),
    supabase.from("vehicle_health_reports")
      .select("kind, bucket_tag, odometer_mi, status, dtcs, reasons, metrics, created_at")
      .eq("vehicle_id", vehicleId).order("created_at", { ascending: false }).limit(500),
    supabase.from("drive_sessions")
      .select("id, started_at, duration_s, sample_count, odometer_band_k, watch_mode, fault_mode, session_signal_stats(signal, n, min_val, max_val, avg_val), dtc_events(code, kind)")
      .eq("vehicle_id", vehicleId).order("started_at", { ascending: false }).limit(50),
  ]);
  if (!veh.data) return reply(404, { error: "not found" });
  return reply(200, { vehicle: veh.data, reports: reps.data ?? [], sessions: sess.data ?? [] });
});
