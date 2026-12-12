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
  // Names must never carry a VIN (older apps sent "Honda" + "(5FNRL5H42BB100219)").
  const noVin = (x: string | null) => {
    if (!x) return null;
    const c = x.replace(/\(?\b(?=[A-HJ-NPR-Z0-9]*\d)[A-HJ-NPR-Z0-9]{11,17}\b\)?/gi, " ").replace(/[()]/g, " ").replace(/\s+/g, " ").trim();
    return c || null;
  };
  const { data: veh, error: vehErr } = await supabase
    .from("vehicles")
    .upsert({
      install_id: installId,
      vin_prefix: vinPrefix,
      // Omit blank names so a later upload never wipes a good make/model.
      ...(noVin(str(v.make)) ? { make: noVin(str(v.make)) } : {}),
      ...(noVin(str(v.model)) ? { model: noVin(str(v.model)) } : {}),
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

  // Capabilities (v5.8.7): what this car answers - protocol, supported-PID bitmaps per computer,
  // modules found by the module scan, Mode 06 tests. Used by the new-car discovery flags.
  // Any VIN-looking text is dropped; size is capped.
  let capsStored = false;
  try {
    const capsRaw = p.capabilities;
    if (capsRaw && typeof capsRaw === "object" && !Array.isArray(capsRaw)) {
      const scrub = (x: unknown, depth = 0): unknown => {
        if (depth > 5) return null;
        if (typeof x === "string") return /[A-HJ-NPR-Z0-9]{17}/i.test(x) ? null : x.slice(0, 200);
        if (typeof x === "number" || typeof x === "boolean" || x === null) return x;
        if (Array.isArray(x)) return x.slice(0, 80).map((y) => scrub(y, depth + 1));
        if (typeof x === "object") {
          const o: Record<string, unknown> = {};
          for (const [k, val] of Object.entries(x as Json).slice(0, 80)) {
            if (/vin|lat|lon|gps|email|owner|address/i.test(k)) continue;
            o[k.slice(0, 40)] = scrub(val, depth + 1);
          }
          return o;
        }
        return null;
      };
      const caps = scrub(capsRaw) as Json;
      if (JSON.stringify(caps).length <= 24000) {
        const now = new Date().toISOString();
        const { data: cur } = await supabase.from("vehicles").select("capabilities").eq("id", veh.id).maybeSingle();
        const merged = { ...((cur?.capabilities as Json) ?? {}), ...caps, updated: now };
        const { error: capErr } = await supabase.from("vehicles").update({
          capabilities: merged, capabilities_at: now,
          ...(str(caps.protocol, 48) ? { obd_protocol: str(caps.protocol, 48) } : {}),
        }).eq("id", veh.id);
        capsStored = !capErr;
        // Fill in the discovery flag this car opened, while it is still waiting for review.
        await supabase.from("vehicle_discovery_flags").update({ capabilities: merged, updated_at: now })
          .eq("first_vehicle_id", veh.id).in("status", ["new", "queued"]);
      }
    }
  } catch { /* capabilities never break ingest */ }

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

  // Optional post-drive alert / 5,000-mile report email via Resend (never fails ingest).
  let emailSent = false;
  try {
    const resendKey = Deno.env.get("RESEND_API_KEY") ?? "";
    const sigSecret = Deno.env.get("EMAIL_SIGNING_SECRET") ?? "";
    const hrKind = hr && typeof hr === "object" ? str(hr.kind, 16) : null;
    const hrStatus = hr && typeof hr === "object" ? str(hr.status, 12) : null;
    const isAlert = dtcRows.length > 0 || hrStatus === "attention" || hrKind === "manifested" || hrKind === "milestone_5k";
    if (isAlert && resendKey && sigSecret.length >= 16) {
      const { data: ep } = await supabase
        .from("email_report_prefs")
        .select("email, owner_name, enabled, verified_at, last_alert_sig, last_alert_sent_at")
        .eq("install_id", installId)
        .maybeSingle();
      if (ep && ep.enabled && ep.verified_at && ep.email) {
        const codes = [...new Set(dtcRows.map((d) => d.code))].sort();
        const sig = `${veh.id}|${hrKind || "dtc"}|${codes.join(",")}`;
        const lastMs = ep.last_alert_sent_at ? Date.parse(String(ep.last_alert_sent_at)) : 0;
        const cooled = ep.last_alert_sig !== sig || !lastMs || (Date.now() - lastMs) >= 6 * 3600 * 1000;
        if (cooled) {
          const esc = (x: unknown) =>
            String(x ?? "").replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;").replace(/"/g, "&quot;");
          const enc = new TextEncoder();
          const key = await crypto.subtle.importKey("raw", enc.encode(sigSecret), { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
          const rawSig = await crypto.subtle.sign("HMAC", key, enc.encode(`unsubscribe:${installId.toLowerCase()}:${String(ep.email).toLowerCase()}`));
          const tok = Array.from(new Uint8Array(rawSig)).map((b) => b.toString(16).padStart(2, "0")).join("");
          const unsub = `${Deno.env.get("SUPABASE_URL")!.replace(/\/$/, "")}/functions/v1/email-reports?action=unsubscribe&i=${encodeURIComponent(installId)}&e=${encodeURIComponent(String(ep.email))}&t=${tok}`;
          const carTitle = [year ? Math.round(year) : null, noVin(str(v.make)), noVin(str(v.model))].filter(Boolean).join(" ") || `Vehicle (${vinPrefix || "OBD2"})`;
          const subject = hrKind === "milestone_5k"
            ? `OBD2 Pro Link — 5,000-Mile Health Report: ${carTitle}`
            : `OBD2 Pro Link — Post-Drive Alert: ${carTitle}${codes.length ? ` (${codes.join(", ")})` : ""}`;
          const html = `<div style="font-family:system-ui,-apple-system,sans-serif;max-width:560px;margin:0 auto;color:#0f172a;line-height:1.5">
            <h2 style="color:${codes.length || hrStatus === "attention" ? "#dc2626" : "#0284c7"}">${esc(subject)}</h2>
            <p>${ep.owner_name ? `Hi ${esc(ep.owner_name)},` : "Hi,"}</p>
            <p>Your recent drive for <strong>${esc(carTitle)}</strong> reported ${codes.length ? `fault code(s): <strong>${esc(codes.join(", "))}</strong>` : `status: <strong>${esc(hrStatus || "milestone")}</strong>`}.</p>
            <p style="font-size:12px;color:#64748b;border-top:1px solid #e2e8f0;padding-top:12px;margin-top:20px">
              Open OBD2 Pro Link for plain-English explanations and repair tips. <a href="${esc(unsub)}">Unsubscribe</a>.
            </p>
          </div>`;
          const from = Deno.env.get("EMAIL_FROM") || "OBD2 Pro Link <reports@obd2prolink.com>";
          const res = await fetch("https://api.resend.com/emails", {
            method: "POST",
            headers: { "Authorization": `Bearer ${resendKey}`, "Content-Type": "application/json" },
            body: JSON.stringify({ from, to: [ep.email], subject, html }),
          });
          if (res.ok) {
            emailSent = true;
            await supabase.from("email_report_prefs").update({
              last_alert_sig: sig,
              last_alert_sent_at: new Date().toISOString(),
              updated_at: new Date().toISOString(),
            }).eq("install_id", installId);
          }
        }
      }
    }
  } catch { /* never break telemetry ingest */ }

  return reply(200, {
    ok: true, session_id: sess.id, vehicle_id: veh.id,
    signals: statRows.length, dtcs: dtcRows.length, health_report: reportStored, email_sent: emailSent, capabilities: capsStored,
  });
});
