// New-car discovery flags (v5.8.7, Claude 2026-12-11).
// Only this repo's GitHub Actions (main branch) can call it: the caller sends GitHub's own signed
// OIDC token, checked against GitHub's public keys. No shared password exists anywhere.
//   GET  -> flags waiting for review, with what the car answered and what drives have recorded
//   POST {id, status, github_issue?, notes?} -> update a flag after the review issue is opened
import { createClient } from "npm:@supabase/supabase-js@2";
import { createRemoteJWKSet, jwtVerify } from "npm:jose@5";

const REPO = "dsolovyo-debug/obd2-pro-link-android";
const AUDIENCE = "obd2-vehicle-flags";
const ISSUER = "https://token.actions.githubusercontent.com";
const JWKS = createRemoteJWKSet(new URL(`${ISSUER}/.well-known/jwks`));
const STATUSES = ["new", "queued", "reviewing", "done", "ignored"];

const supabase = createClient(Deno.env.get("SUPABASE_URL")!, Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!, {
  auth: { persistSession: false },
});
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json" } });

async function callerOk(req: Request): Promise<boolean> {
  const tok = (req.headers.get("authorization") || "").replace(/^Bearer\s+/i, "");
  if (!tok) return false;
  try {
    const { payload } = await jwtVerify(tok, JWKS, { issuer: ISSUER, audience: AUDIENCE });
    return payload.repository === REPO && payload.ref === "refs/heads/main";
  } catch {
    return false;
  }
}

Deno.serve(async (req) => {
  if (!(await callerOk(req))) return reply(401, { error: "unauthorized" });

  if (req.method === "GET") {
    const url = new URL(req.url);
    const status = url.searchParams.get("status") || "new";
    if (!STATUSES.includes(status)) return reply(400, { error: "status" });
    const { data: flags, error } = await supabase
      .from("vehicle_discovery_flags")
      .select("id, platform_key, make, model, model_year, wmi, reason, status, first_seen_at, vehicles_seen, capabilities, github_issue")
      .eq("status", status).order("first_seen_at").limit(20);
    if (error) return reply(500, { error: "flags" });
    const out = [];
    for (const f of flags ?? []) {
      // Every car of this platform (same make / model / year), never the install or VIN.
      const { data: vehs } = await supabase.from("vehicles")
        .select("id, make, model, model_year, vin_prefix, obd_protocol, capabilities");
      const key = f.platform_key;
      const ids = (vehs ?? []).filter((v) => platformKey(v) === key).map((v) => v.id);
      let signals: unknown[] = [], dtcs: unknown[] = [], drives = 0;
      if (ids.length) {
        const { data: sess } = await supabase.from("drive_sessions").select("id").in("vehicle_id", ids).limit(500);
        const sids = (sess ?? []).map((s) => s.id);
        drives = sids.length;
        if (sids.length) {
          const { data: st } = await supabase.from("session_signal_stats")
            .select("signal, n, min_val, max_val, avg_val").in("session_id", sids).limit(3000);
          const agg: Record<string, { n: number; min: number | null; max: number | null }> = {};
          for (const r of st ?? []) {
            const a = agg[r.signal] ??= { n: 0, min: null, max: null };
            a.n += r.n ?? 0;
            if (r.min_val !== null) a.min = a.min === null ? r.min_val : Math.min(a.min, r.min_val);
            if (r.max_val !== null) a.max = a.max === null ? r.max_val : Math.max(a.max, r.max_val);
          }
          signals = Object.entries(agg).map(([signal, a]) => ({ signal, ...a })).sort((x, y) => y.n - x.n);
        }
        const { data: d } = await supabase.from("dtc_events").select("code, kind").in("vehicle_id", ids).limit(200);
        dtcs = d ?? [];
      }
      out.push({ ...f, drives, signals, dtcs });
    }
    return reply(200, { flags: out });
  }

  if (req.method === "POST") {
    let b: Record<string, unknown>;
    try { b = await req.json(); } catch { return reply(400, { error: "json" }); }
    const id = Number(b.id);
    const status = String(b.status || "");
    if (!Number.isInteger(id) || !STATUSES.includes(status)) return reply(400, { error: "id/status" });
    const upd: Record<string, unknown> = { status, updated_at: new Date().toISOString() };
    if (Number.isInteger(Number(b.github_issue))) upd.github_issue = Number(b.github_issue);
    if (typeof b.notes === "string") upd.notes = b.notes.slice(0, 2000);
    const { error } = await supabase.from("vehicle_discovery_flags").update(upd).eq("id", id);
    return error ? reply(500, { error: "update" }) : reply(200, { ok: true });
  }
  return reply(405, { error: "GET or POST" });
});

// Same rule as the database function vehicle_platform_key().
function platformKey(v: { make: string | null; model: string | null; model_year: number | null; vin_prefix: string | null }) {
  const mk = (v.make || "").trim();
  if (!mk || mk.toLowerCase() === "fleet") {
    return v.vin_prefix ? `vin:${v.vin_prefix.slice(0, 8).toUpperCase()}|${v.model_year ?? "?"}` : null;
  }
  return `${mk.toLowerCase()}|${(v.model || "").trim().split(" ")[0].toLowerCase()}|${v.model_year ?? "?"}`;
}
