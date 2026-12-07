// How common a trouble code is on similar cars, from OBD2 Pro Link's own data.
//   POST { code: "P0301", vin_prefix: "KMHLN4DJ" }  (first 8 VIN characters = maker + model family)
//   -> { enough: true, similar_cars: 42, with_code: 5 }  or  { enough: false }
// Read-only aggregate counts. Answers only when at least MIN_CARS similar cars exist, so a
// single car can never be singled out. Claude 2026-12-06.
import { createClient } from "npm:@supabase/supabase-js@2";

const supabase = createClient(
  Deno.env.get("SUPABASE_URL")!,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);
const MIN_CARS = 5;
const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info",
};
const reply = (status: number, body: unknown) =>
  new Response(JSON.stringify(body), { status, headers: { ...CORS, "Content-Type": "application/json" } });

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return reply(405, { error: "POST only" });
  let b: Record<string, unknown> = {};
  try { b = await req.json(); } catch { return reply(400, { error: "invalid JSON" }); }
  const code = String(b.code ?? "").toUpperCase();
  const prefix = String(b.vin_prefix ?? "").toUpperCase().slice(0, 8);
  if (!/^[PBCU][0-9A-F]{4}$/.test(code) || !/^[A-HJ-NPR-Z0-9]{8}$/.test(prefix)) return reply(400, { error: "code or vin_prefix" });

  const { count, error } = await supabase.from("vehicles").select("id", { count: "exact", head: true }).like("vin_prefix", `${prefix}%`);
  if (error) return reply(500, { error: "lookup_failed" });
  const similar = count ?? 0;
  if (similar < MIN_CARS) return reply(200, { enough: false });

  const { data: hits, error: e2 } = await supabase.from("dtc_events")
    .select("vehicle_id, vehicles!inner(vin_prefix)").eq("code", code).like("vehicles.vin_prefix", `${prefix}%`).limit(20000);
  if (e2) return reply(500, { error: "lookup_failed" });
  const withCode = new Set((hits ?? []).map((h) => h.vehicle_id)).size;
  return reply(200, { enough: true, similar_cars: similar, with_code: withCode });
});
