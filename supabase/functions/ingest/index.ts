// OBD2 Pro Link telemetry ingest (Supabase Edge Function, Deno).
// The app POSTs one JSON batch per drive session. This function:
//   - refuses batches without a recorded consent version,
//   - cuts VINs to 11 characters and drops any location or contact fields,
//   - rate-limits each install,
//   - writes with the service role (tables have RLS on with no public policies).
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);

const MAX_SESSIONS_PER_HOUR = 30;
const MAX_SIGNALS = 300;
const MAX_DTCS = 100;
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const VIN_RE = /^[A-HJ-NPR-Z0-9]{11,17}$/;
const DTC_RE = /^[PCBU][0-9A-F]{4}$/;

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

  // Rate limit per install.
  const hourAgo = new Date(Date.now() - 3600_000).toISOString();
  const { count } = await supabase
    .from("drive_sessions")
    .select("id", { count: "exact", head: true })
    .eq("install_id", installId)
    .gte("created_at", hourAgo);
  if ((count ?? 0) >= MAX_SESSIONS_PER_HOUR) return reply(429, { error: "rate limited" });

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

  // Vehicle: only coarse identity, never the full VIN.
  const v = (p.vehicle ?? {}) as Json;
  const rawVin = (str(v.vin, 17) ?? "").toUpperCase();
  const vinPrefix = VIN_RE.test(rawVin) ? rawVin.slice(0, 11) : null;
  const year = num(v.model_year);
  const { data: veh, error: vehErr } = await supabase
    .from("vehicles")
    .upsert({
      install_id: installId,
      vin_prefix: vinPrefix,
      make: str(v.make),
      model: str(v.model),
      model_year: year && year >= 1980 && year <= 2100 ? Math.round(year) : null,
      engine: str(v.engine),
      fuel_type: str(v.fuel_type, 24),
      obd_protocol: str(v.obd_protocol, 48),
    }, { onConflict: "install_id,vin_prefix" })
    .select("id")
    .single();
  if (vehErr || !veh) return reply(500, { error: "vehicle" });

  // Session summary.
  const s = (p.session ?? {}) as Json;
  const clientSession = str(s.client_session, 80);
  const startedAt = str(s.started_at, 40);
  if (!clientSession || !startedAt) return reply(400, { error: "session" });
  const odo = num(s.odometer_mi);
  const { data: sess, error: sessErr } = await supabase
    .from("drive_sessions")
    .upsert({
      install_id: installId,
      vehicle_id: veh.id,
      client_session: clientSession,
      started_at: startedAt,
      duration_s: num(s.duration_s),
      odometer_band_k: odo !== null && odo >= 0 ? Math.floor(odo / 1000) : null,
      sample_count: num(s.sample_count),
      watch_mode: s.watch_mode === true,
      fault_mode: s.fault_mode === true,
      app_version: appVersion,
    }, { onConflict: "install_id,client_session" })
    .select("id, odometer_band_k")
    .single();
  if (sessErr || !sess) return reply(500, { error: "session" });

  // Signal stats: { "coolantF": {n, min, max, avg}, ... }. Location-like names are dropped.
  const stats = (p.signal_stats ?? {}) as Record<string, Json>;
  const statRows = Object.entries(stats)
    .filter(([k]) => !/lat|lon|gps|location|speed_limit|address|email|name/i.test(k))
    .slice(0, MAX_SIGNALS)
    .map(([signal, st]) => ({
      session_id: sess.id,
      signal: signal.slice(0, 64),
      n: Math.max(0, Math.round(num(st?.n) ?? 0)),
      min_val: num(st?.min),
      max_val: num(st?.max),
      avg_val: num(st?.avg),
    }))
    .filter((r) => r.n > 0);
  if (statRows.length) {
    await supabase.from("session_signal_stats").upsert(statRows, { onConflict: "session_id,signal" });
  }

  // Supported signals map: { "01_0C": true, "01_5C": false, ... }
  const supported = (p.supported_signals ?? {}) as Record<string, unknown>;
  const supRows = Object.entries(supported)
    .slice(0, MAX_SIGNALS)
    .filter(([, val]) => typeof val === "boolean")
    .map(([signal, val]) => ({
      vehicle_id: veh.id,
      signal: signal.slice(0, 64),
      supported: val as boolean,
      last_seen_at: new Date().toISOString(),
    }));
  if (supRows.length) {
    await supabase.from("vehicle_supported_signals").upsert(supRows, { onConflict: "vehicle_id,signal" });
  }

  // Fault codes: [{ code: "P0420", kind: "stored" }, ...]
  const dtcs = Array.isArray(p.dtcs) ? p.dtcs.slice(0, MAX_DTCS) : [];
  const dtcRows = dtcs
    .map((d) => d as Json)
    .map((d) => ({ code: (str(d.code, 5) ?? "").toUpperCase(), kind: str(d.kind, 10) ?? "stored" }))
    .filter((d) => DTC_RE.test(d.code) && ["stored", "pending", "permanent"].includes(d.kind))
    .map((d) => ({
      session_id: sess.id,
      vehicle_id: veh.id,
      code: d.code,
      kind: d.kind,
      odometer_band_k: sess.odometer_band_k,
    }));
  if (dtcRows.length) await supabase.from("dtc_events").insert(dtcRows);

  // Optional health report for this drive (milestone or issue event), computed on the phone.
  // This is the owner's own history, readable later through my-reports.
  let reportStored = false;
  const hr = p.health_report as Json | undefined;
  const KINDS = ["baseline", "milestone_1k", "milestone_5k", "milestone_6m", "monthly", "manifested", "resolved"];
  const STATUSES = ["healthy", "watch", "attention"];
  if (hr && typeof hr === "object") {
    const kind = str(hr.kind, 16);
    const status = str(hr.status, 12);
    if (kind && KINDS.includes(kind) && status && STATUSES.includes(status)) {
      const hOdo = num(hr.odometer_mi);
      const strList = (v: unknown, max: number) =>
        Array.isArray(v) ? v.filter((x) => typeof x === "string").slice(0, max).map((x) => (x as string).slice(0, 160)) : [];
      const metrics = hr.metrics && typeof hr.metrics === "object" ? hr.metrics : {};
      const { error: hrErr } = await supabase.from("vehicle_health_reports").upsert({
        install_id: installId,
        vehicle_id: veh.id,
        session_id: sess.id,
        kind,
        bucket_tag: str(hr.bucket_tag, 40),
        odometer_mi: hOdo !== null && hOdo >= 0 ? Math.round(hOdo) : null,
        status,
        dtcs: strList(hr.dtcs, 50).map((c) => c.toUpperCase()).filter((c) => DTC_RE.test(c)),
        reasons: strList(hr.reasons, 20),
        metrics: JSON.stringify(metrics).length <= 8000 ? metrics : {},
      }, { onConflict: "vehicle_id,kind,bucket_tag", ignoreDuplicates: true });
      reportStored = !hrErr;
    }
  }

  return reply(200, {
    ok: true, session_id: sess.id, vehicle_id: veh.id,
    signals: statRows.length, dtcs: dtcRows.length, health_report: reportStored,
  });
});
