// OBD2 Pro Link automated email health reports (Supabase Edge Function, Deno).
// Replaces the legacy Google Drive Apps Script mailer so every Play Store user can receive:
//   - Double opt-in email confirmation (HMAC-SHA256 signed verify/unsubscribe links)
//   - Test health report email (10-minute cooldown)
//   - Scheduled monthly digest (triggered via POST { action: "monthly_digest" } with x-cron-key)
// Post-drive fault & 5,000-mile alerts are triggered from ingest when email_report_prefs is verified.
//
// Required Supabase Edge Function Secrets:
//   RESEND_API_KEY       - Resend API key for outbound email delivery
//   EMAIL_SIGNING_SECRET - Random >=16-char secret for HMAC verify/unsubscribe tokens
// Optional Secrets:
//   EMAIL_FROM           - Sender address (default: "OBD2 Pro Link <reports@obd2prolink.com>")
//   EMAIL_CRON_KEY       - Secret header x-cron-key for monthly_digest (falls back to ADMIN_KEY)
import { createClient } from "npm:@supabase/supabase-js@2";

const SUPABASE_URL = Deno.env.get("SUPABASE_URL")!;
const supabase = createClient(
  SUPABASE_URL,
  Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  { auth: { persistSession: false } },
);

const RESEND_API_KEY = Deno.env.get("RESEND_API_KEY") ?? "";
const EMAIL_FROM = Deno.env.get("EMAIL_FROM") || "OBD2 Pro Link <reports@obd2prolink.com>";
const SIGNING_SECRET = Deno.env.get("EMAIL_SIGNING_SECRET") ?? "";
const CRON_KEY = Deno.env.get("EMAIL_CRON_KEY") || Deno.env.get("ADMIN_KEY") || "";

const CONFIRM_COOLDOWN_MS = 30 * 60 * 1000; // 30 min per install
const TEST_COOLDOWN_MS = 10 * 60 * 1000;    // 10 min per install
const DIGEST_MIN_GAP_MS = 25 * 24 * 3600 * 1000;

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]{2,}$/;

const CORS = {
  "Access-Control-Allow-Origin": "*",
  "Access-Control-Allow-Methods": "GET, POST, OPTIONS",
  "Access-Control-Allow-Headers": "authorization, apikey, content-type, x-client-info, x-cron-key",
};

const reply = (status: number, body: Record<string, unknown>) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { ...CORS, "Content-Type": "application/json" },
  });

const esc = (s: unknown) =>
  String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&#39;");

function sameStr(a: string, b: string): boolean {
  if (!a || !b || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function hmacToken(purpose: string, installId: string, email: string): Promise<string> {
  const enc = new TextEncoder();
  const key = await crypto.subtle.importKey(
    "raw",
    enc.encode(SIGNING_SECRET),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = await crypto.subtle.sign(
    "HMAC",
    key,
    enc.encode(`${purpose}:${installId.toLowerCase()}:${email.toLowerCase()}`),
  );
  return Array.from(new Uint8Array(sig))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

function functionBaseUrl(): string {
  return `${SUPABASE_URL.replace(/\/$/, "")}/functions/v1/email-reports`;
}

async function buildActionUrl(action: "verify" | "unsubscribe", installId: string, email: string): Promise<string> {
  const token = await hmacToken(action, installId, email);
  return `${functionBaseUrl()}?action=${action}&i=${encodeURIComponent(installId)}&e=${encodeURIComponent(email)}&t=${token}`;
}

async function sendResendEmail(to: string, subject: string, html: string): Promise<{ ok: boolean; error?: string }> {
  if (!RESEND_API_KEY) return { ok: false, error: "RESEND_API_KEY not configured" };
  const res = await fetch("https://api.resend.com/emails", {
    method: "POST",
    headers: {
      "Authorization": `Bearer ${RESEND_API_KEY}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({ from: EMAIL_FROM, to: [to], subject, html }),
  });
  if (!res.ok) {
    const txt = await res.text().catch(() => "");
    return { ok: false, error: `Resend ${res.status}: ${txt.slice(0, 160)}` };
  }
  return { ok: true };
}

function htmlPage(title: string, message: string): Response {
  const body = `<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${esc(title)} — OBD2 Pro Link</title><style>body{font-family:system-ui,-apple-system,sans-serif;background:#080c15;color:#e2e8f0;max-width:520px;margin:48px auto;padding:20px;line-height:1.6}.card{background:#111827;border:1px solid #1e293b;border-radius:14px;padding:24px}h1{color:#38bdf8;font-size:1.25rem;margin-top:0}</style></head><body><div class="card"><h1>${esc(title)}</h1><p>${esc(message)}</p></div></body></html>`;
  return new Response(body, {
    status: 200,
    headers: { "Content-Type": "text/html; charset=utf-8", "X-Content-Type-Options": "nosniff" },
  });
}

function statusBadge(status: string): string {
  const s = status.toLowerCase();
  const bg = s === "attention" ? "#ef4444" : s === "watch" ? "#f59e0b" : "#10b981";
  const label = s === "attention" ? "Attention" : s === "watch" ? "Watch" : "Healthy";
  return `<span style="display:inline-block;padding:2px 8px;border-radius:999px;background:${bg};color:#fff;font-size:11px;font-weight:700">${label}</span>`;
}

async function buildDigestHtml(
  installId: string,
  email: string,
  ownerName: string,
  isTest: boolean,
): Promise<{ html: string; vehicleCount: number }> {
  const { data: vehicles } = await supabase
    .from("vehicles")
    .select("id, vin_prefix, make, model, model_year, created_at")
    .eq("install_id", installId)
    .order("created_at", { ascending: false })
    .limit(20);

  const vList = vehicles ?? [];
  const ids = vList.map((v) => v.id);
  const { data: reports } = ids.length
    ? await supabase
      .from("vehicle_health_reports")
      .select("vehicle_id, kind, odometer_mi, status, dtcs, reasons, created_at")
      .in("vehicle_id", ids)
      .eq("install_id", installId)
      .order("created_at", { ascending: false })
      .limit(100)
    : { data: [] };

  const { data: sessions } = ids.length
    ? await supabase
      .from("drive_sessions")
      .select("vehicle_id, started_at, duration_s, odometer_band_k, dtc_events(code)")
      .in("vehicle_id", ids)
      .eq("install_id", installId)
      .order("started_at", { ascending: false })
      .limit(50)
    : { data: [] };

  const greeting = ownerName ? `Hi ${esc(ownerName)},` : "Hi,";
  const unsubUrl = await buildActionUrl("unsubscribe", installId, email);

  const cards = vList.map((v) => {
    const title = [v.model_year, v.make, v.model].filter(Boolean).join(" ") || `Vehicle (${v.vin_prefix || "OBD2"})`;
    const latestRep = (reports ?? []).find((r) => r.vehicle_id === v.id);
    const latestSess = (sessions ?? []).find((s) => s.vehicle_id === v.id);
    const status = latestRep?.status || ((latestSess?.dtc_events as unknown[] | undefined)?.length ? "attention" : "healthy");
    const odoText = latestRep?.odometer_mi != null
      ? `${Number(latestRep.odometer_mi).toLocaleString()} mi`
      : latestSess?.odometer_band_k != null
      ? `~${(Number(latestSess.odometer_band_k) * 1000).toLocaleString()} mi`
      : "Odometer not reported yet";
    const dtcs = latestRep?.dtcs?.length
      ? latestRep.dtcs
      : ((latestSess?.dtc_events as { code: string }[] | undefined) ?? []).map((d) => d.code);
    const uniqueDtcs = [...new Set(dtcs)];
    const lastDate = (latestRep?.created_at || latestSess?.started_at || v.created_at || "").slice(0, 10);
    const dtcLine = uniqueDtcs.length
      ? `<p style="margin:6px 0 0;color:#b91c1c;font-size:13px"><strong>Fault codes:</strong> ${esc(uniqueDtcs.join(", "))}</p>`
      : `<p style="margin:6px 0 0;color:#047857;font-size:13px">No active fault codes reported.</p>`;
    const reasonsLine = latestRep?.reasons?.length
      ? `<p style="margin:4px 0 0;color:#475569;font-size:12px">${esc(latestRep.reasons.join(" · "))}</p>`
      : "";
    return `<div style="border:1px solid #e2e8f0;border-radius:10px;padding:14px;margin:12px 0">
      <div style="display:flex;justify-content:space-between;align-items:center;gap:8px">
        <strong style="font-size:15px;color:#0f172a">${esc(title)}</strong> ${statusBadge(status)}
      </div>
      <p style="margin:4px 0 0;color:#64748b;font-size:12px">${esc(odoText)} · Last check: ${esc(lastDate)}</p>
      ${dtcLine}${reasonsLine}
    </div>`;
  }).join("");

  const emptyNote = vList.length === 0
    ? `<p style="color:#475569;font-size:13px">No drives have been uploaded to Supabase from this phone yet. Enable <strong>Share anonymous car data</strong> in Settings &rarr; Preferences and complete one drive to populate your vehicle cards.</p>`
    : "";

  const html = `<div style="font-family:system-ui,-apple-system,sans-serif;max-width:580px;margin:0 auto;color:#0f172a;line-height:1.5">
    <h2 style="margin-bottom:4px;color:#0284c7">${isTest ? "Test " : ""}OBD2 Pro Link Vehicle Health Summary</h2>
    <p style="margin-top:0">${greeting}</p>
    <p style="font-size:13px;color:#334155">Here is the latest health summary for your vehicles linked to OBD2 Pro Link.</p>
    ${cards}${emptyNote}
    <p style="margin-top:20px;font-size:12px;color:#64748b;border-top:1px solid #e2e8f0;padding-top:12px">
      You are receiving this because you confirmed automated health reports in OBD2 Pro Link.
      <a href="${esc(unsubUrl)}">Unsubscribe / stop these emails</a>.
    </p>
  </div>`;

  return { html, vehicleCount: vList.length };
}

Deno.serve(async (req) => {
  if (req.method === "OPTIONS") return new Response(null, { status: 204, headers: CORS });

  // GET: verify email or unsubscribe via signed link
  if (req.method === "GET") {
    if (SIGNING_SECRET.length < 16) return htmlPage("Service unavailable", "Email reports are not configured yet.");
    const url = new URL(req.url);
    const action = url.searchParams.get("action") ?? "";
    const installId = (url.searchParams.get("i") ?? "").trim();
    const email = (url.searchParams.get("e") ?? "").trim().toLowerCase();
    const token = (url.searchParams.get("t") ?? "").trim();

    if (!UUID_RE.test(installId) || !EMAIL_RE.test(email) || !token) {
      return htmlPage("Link not valid", "This link is incomplete or invalid.");
    }
    if (action === "verify") {
      const expected = await hmacToken("verify", installId, email);
      if (!sameStr(token, expected)) {
        return htmlPage("Link not valid", "This confirmation link is invalid or expired.");
      }
      const { data: row } = await supabase
        .from("email_report_prefs")
        .select("install_id, email")
        .eq("install_id", installId)
        .maybeSingle();
      if (!row || String(row.email).toLowerCase() !== email) {
        return htmlPage("Not found", "No matching email preference was found for this link.");
      }
      await supabase
        .from("email_report_prefs")
        .update({ verified_at: new Date().toISOString(), enabled: true, updated_at: new Date().toISOString() })
        .eq("install_id", installId);
      return htmlPage("Email confirmed", `Automated OBD2 Pro Link health reports are now active for ${email}. You can close this page.`);
    }
    if (action === "unsubscribe") {
      const expected = await hmacToken("unsubscribe", installId, email);
      if (!sameStr(token, expected)) {
        return htmlPage("Link not valid", "This unsubscribe link is invalid.");
      }
      await supabase.from("email_report_prefs").delete().eq("install_id", installId).eq("email", email);
      return htmlPage("Unsubscribed", `${email} will not receive any more OBD2 Pro Link emails.`);
    }
    return htmlPage("Unknown action", "This link is not recognized.");
  }

  if (req.method !== "POST") return reply(405, { error: "GET or POST only" });

  let body: Record<string, unknown> = {};
  try {
    body = await req.json();
  } catch {
    return reply(400, { error: "invalid JSON" });
  }
  const action = String(body.action ?? "").trim();

  // Scheduled monthly digest (cron / admin only)
  if (action === "monthly_digest") {
    if (CRON_KEY.length < 16 || !RESEND_API_KEY || SIGNING_SECRET.length < 16) {
      return reply(503, { error: "email digest not configured" });
    }
    if (!sameStr(req.headers.get("x-cron-key") ?? "", CRON_KEY)) {
      await new Promise((r) => setTimeout(r, 750));
      return reply(401, { error: "unauthorized" });
    }
    const cutoff = new Date(Date.now() - DIGEST_MIN_GAP_MS).toISOString();
    const { data: rows, error } = await supabase
      .from("email_report_prefs")
      .select("install_id, email, owner_name, last_digest_sent_at")
      .eq("enabled", true)
      .not("verified_at", "is", null)
      .limit(200);
    if (error) return reply(500, { error: "query failed" });

    let sent = 0;
    let skipped = 0;
    for (const r of rows ?? []) {
      if (r.last_digest_sent_at && String(r.last_digest_sent_at) > cutoff) {
        skipped++;
        continue;
      }
      const { html, vehicleCount } = await buildDigestHtml(r.install_id, r.email, r.owner_name ?? "", false);
      if (vehicleCount === 0) {
        skipped++;
        continue;
      }
      const res = await sendResendEmail(r.email, "OBD2 Pro Link — Monthly Vehicle Health Digest", html);
      if (res.ok) {
        sent++;
        await supabase
          .from("email_report_prefs")
          .update({ last_digest_sent_at: new Date().toISOString(), updated_at: new Date().toISOString() })
          .eq("install_id", r.install_id);
      }
    }
    return reply(200, { ok: true, sent, skipped });
  }

  const installId = String(body.install_id ?? "").trim();
  if (!UUID_RE.test(installId)) return reply(400, { error: "install_id" });

  // Save or clear preferences
  if (action === "save_prefs") {
    const email = String(body.email ?? "").trim().toLowerCase().slice(0, 120);
    const ownerName = String(body.owner_name ?? "").trim().slice(0, 80);
    const enabled = body.enabled !== false;

    if (!email) {
      await supabase.from("email_report_prefs").delete().eq("install_id", installId);
      return reply(200, { ok: true, cleared: true, message: "Email preferences cleared." });
    }
    if (!EMAIL_RE.test(email)) return reply(400, { error: "invalid email" });

    const rawVehicles = Array.isArray(body.vehicles) ? body.vehicles.slice(0, 20) : [];
    const vehicles = rawVehicles.map((v) => {
      const o = (v && typeof v === "object") ? (v as Record<string, unknown>) : {};
      const vin = String(o.vin ?? "").toUpperCase().replace(/[^A-HJ-NPR-Z0-9]/g, "").slice(0, 11);
      return { vin_prefix: vin, name: String(o.name ?? "").trim().slice(0, 64) };
    }).filter((v) => v.name || v.vin_prefix);

    const { data: existing } = await supabase
      .from("email_report_prefs")
      .select("email, verified_at, last_confirm_sent_at")
      .eq("install_id", installId)
      .maybeSingle();

    const sameEmail = existing && String(existing.email).toLowerCase() === email;
    const alreadyVerified = Boolean(sameEmail && existing?.verified_at);
    const nowIso = new Date().toISOString();

    const { error: upErr } = await supabase.from("email_report_prefs").upsert({
      install_id: installId,
      email,
      owner_name: ownerName || null,
      enabled,
      verified_at: alreadyVerified ? existing.verified_at : null,
      vehicles,
      updated_at: nowIso,
    });
    if (upErr) return reply(500, { error: "save failed" });

    if (alreadyVerified) {
      return reply(200, {
        ok: true,
        verified: true,
        confirmation_sent: false,
        message: enabled
          ? `Active for ${email} — monthly digest, 5,000-mi reports & post-drive alerts.`
          : `Paused for ${email} — toggle Enabled to resume automated reports.`,
      });
    }

    if (!RESEND_API_KEY || SIGNING_SECRET.length < 16) {
      return reply(503, {
        ok: false,
        saved: true,
        error: "email service not configured yet",
        message: "Preferences saved, but outbound email is not enabled on the server yet.",
      });
    }

    const lastSentMs = existing?.last_confirm_sent_at ? Date.parse(String(existing.last_confirm_sent_at)) : 0;
    if (sameEmail && lastSentMs && (Date.now() - lastSentMs) < CONFIRM_COOLDOWN_MS) {
      return reply(200, {
        ok: true,
        verified: false,
        confirmation_sent: false,
        message: `Confirmation email was already sent to ${email} recently — check your inbox and tap the link.`,
      });
    }

    const verifyUrl = await buildActionUrl("verify", installId, email);
    const confirmHtml = `<div style="font-family:system-ui,-apple-system,sans-serif;max-width:520px;margin:0 auto;color:#0f172a;line-height:1.5">
      <h2 style="color:#0284c7">Confirm your email for OBD2 Pro Link</h2>
      <p>${ownerName ? `Hi ${esc(ownerName)},` : "Hi,"}</p>
      <p>Tap the button below to confirm <strong>${esc(email)}</strong> for automated vehicle health reports (monthly summaries, 5,000-mile reports, and post-drive fault alerts).</p>
      <p style="margin:20px 0"><a href="${esc(verifyUrl)}" style="display:inline-block;padding:12px 20px;background:#0284c7;color:#fff;text-decoration:none;border-radius:8px;font-weight:700">Confirm Email Address</a></p>
      <p style="font-size:12px;color:#64748b">If this wasn't you, ignore this email and nothing will be sent.</p>
    </div>`;

    const sent = await sendResendEmail(email, "Confirm your email for OBD2 Pro Link vehicle reports", confirmHtml);
    if (!sent.ok) return reply(502, { error: "send failed", message: "Could not send confirmation email right now. Please try again later." });

    await supabase
      .from("email_report_prefs")
      .update({ last_confirm_sent_at: nowIso })
      .eq("install_id", installId);

    return reply(200, {
      ok: true,
      verified: false,
      confirmation_sent: true,
      message: `Confirmation email sent to ${email}. Tap the link in your inbox to start receiving reports.`,
    });
  }

  // Send immediate test report
  if (action === "send_test") {
    if (!RESEND_API_KEY || SIGNING_SECRET.length < 16) {
      return reply(503, { error: "email service not configured yet", message: "Outbound email is not enabled on the server yet." });
    }
    const { data: row } = await supabase
      .from("email_report_prefs")
      .select("email, owner_name, verified_at, last_test_sent_at")
      .eq("install_id", installId)
      .maybeSingle();

    if (!row || !row.email) {
      return reply(400, { error: "no email saved", message: "Enter and save your email address first." });
    }
    if (!row.verified_at) {
      return reply(409, {
        error: "not verified",
        needs_verification: true,
        message: `Please tap the confirmation link sent to ${row.email} before sending a test report.`,
      });
    }
    const lastTestMs = row.last_test_sent_at ? Date.parse(String(row.last_test_sent_at)) : 0;
    if (lastTestMs && (Date.now() - lastTestMs) < TEST_COOLDOWN_MS) {
      return reply(429, { error: "rate limited", message: "Test email already sent recently; try again in 10 minutes." });
    }

    const { html, vehicleCount } = await buildDigestHtml(installId, row.email, row.owner_name ?? "", true);
    const sent = await sendResendEmail(row.email, "OBD2 Pro Link — Test Vehicle Health Report", html);
    if (!sent.ok) return reply(502, { error: "send failed", message: "Could not send test email right now." });

    await supabase
      .from("email_report_prefs")
      .update({ last_test_sent_at: new Date().toISOString() })
      .eq("install_id", installId);

    return reply(200, {
      ok: true,
      vehicle_count: vehicleCount,
      message: `Test report sent to ${row.email} (${vehicleCount} vehicle${vehicleCount === 1 ? "" : "s"}).`,
    });
  }

  return reply(400, { error: "unknown action" });
});
