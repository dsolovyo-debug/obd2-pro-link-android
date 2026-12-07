// Deletes everything stored for one app install (vehicles, sessions, stats, fault codes cascade).
// The app calls this from Settings -> "Delete my shared data" and when the user withdraws consent.
// The install_id is a random UUID known only to that phone, so it works as the deletion credential.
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

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });
  if (req.method !== "POST") return new Response("POST only", { status: 405, headers: CORS });
  let installId = "";
  try {
    installId = String((await req.json()).install_id ?? "");
  } catch { /* fall through */ }
  if (!UUID_RE.test(installId)) {
    return new Response(JSON.stringify({ error: "install_id" }), { status: 400, headers: CORS });
  }
  const [{ error: e1 }, { error: e2 }] = await Promise.all([
    supabase.from("installs").delete().eq("install_id", installId),
    supabase.from("email_report_prefs").delete().eq("install_id", installId),
  ]);
  const error = e1 || e2;
  return new Response(JSON.stringify(error ? { error: "delete failed" } : { ok: true, deleted: true }), {
    status: error ? 500 : 200,
    headers: { ...CORS, "Content-Type": "application/json" },
  });
});
