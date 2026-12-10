// Returns the caller's own vehicles and their health report history (1k / 5k-mile milestones,
// issues manifested / resolved). The caller proves ownership with the install_id that only their
// phone knows. Later, when the app has sign-in for subscriptions, this switches to the account id
// so reports follow the user to a new phone.
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
};
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });
  let body: Record<string, unknown> = {};
  try { body = await req.json(); } catch { /* empty */ }
  const installId = String(body.install_id ?? "");
  const vehicleId = body.vehicle_id ? String(body.vehicle_id) : null;
  if (!UUID_RE.test(installId)) return reply(400, { error: "install_id" });
  if (vehicleId && !UUID_RE.test(vehicleId)) return reply(400, { error: "vehicle_id" });

  let vq = supabase.from("vehicles")
    .select("id, vin_prefix, make, model, model_year, engine, fuel_type, created_at")
    .eq("install_id", installId);
  if (vehicleId) vq = vq.eq("id", vehicleId);
  const { data: vehicles, error: vErr } = await vq;
  if (vErr) return reply(500, { error: "vehicles" });
  if (!vehicles?.length) return reply(200, { vehicles: [] });

  const ids = vehicles.map((v) => v.id);
  const { data: reports, error: rErr } = await supabase.from("vehicle_health_reports")
    .select("vehicle_id, kind, bucket_tag, odometer_mi, status, dtcs, reasons, metrics, created_at")
    .in("vehicle_id", ids)
    .eq("install_id", installId)
    .order("created_at", { ascending: false })
    .limit(500);
  if (rErr) return reply(500, { error: "reports" });

  // The caller's own recent drives (timing, fault codes, per-signal min/avg/max), newest first.
  const { data: sessions, error: sErr } = await supabase.from("drive_sessions")
    .select("id, vehicle_id, started_at, duration_s, sample_count, odometer_band_k, dtc_events(code), session_signal_stats(signal, n, min_val, max_val, avg_val)")
    .in("vehicle_id", ids)
    .eq("install_id", installId)
    .order("started_at", { ascending: false })
    .limit(200);
  if (sErr) return reply(500, { error: "sessions" });

  return reply(200, {
    vehicles: vehicles.map((v) => ({
      ...v,
      reports: (reports ?? []).filter((r) => r.vehicle_id === v.id),
      sessions: (sessions ?? []).filter((x) => x.vehicle_id === v.id).slice(0, 20),
    })),
  });
});
