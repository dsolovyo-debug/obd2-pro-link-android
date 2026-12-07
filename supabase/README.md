# Telemetry & Email Reports Backend (Supabase)

Anonymous, opt-in vehicle telemetry, automated email health reports, Ask AI, and Play billing
entitlements for OBD2 Pro Link. No GPS or full VINs are ever stored.

## What's here
- `migrations/20261205000000_telemetry_schema.sql`: tables for installs, vehicles (VIN cut to
  11 characters), drive sessions, per-signal stats, supported signals and fault codes. RLS on,
  no public policies.
- `migrations/20261207000000_email_reports.sql`: `email_report_prefs` table for double opt-in
  automated email health reports (monthly digest, 5,000-mile reports, post-drive alerts).
- `functions/ingest`: the only write path for drive summaries. Checks consent, strips identifying
  fields, rate-limits each install, and triggers post-drive / 5k-mile alert emails via Resend if
  configured and verified.
- `functions/email-reports`: double opt-in confirmation (`GET ?action=verify`), unsubscribe
  (`GET ?action=unsubscribe`), save/test endpoints (`POST`), and scheduled monthly digest
  (`POST { action: "monthly_digest" }` with `x-cron-key`).
- `functions/fleet-readonly`: dedicated GET-only read-only analyst endpoint protected by
  `READONLY_ANALYST_KEY` (`x-readonly-key` header). Strips all PII (no `install_id`, `email`,
  `owner_name`, full VIN, or billing fields).
- `functions/delete-my-data`: deletes everything for one install (including `email_report_prefs`).

## Live project (set up 2026-12-05)
- Project `obd2-telemetry` (ref `clckvuwcxfotwgmcvxfh`), org "OBD2 Pro Link", free plan.
- Functions: `https://clckvuwcxfotwgmcvxfh.supabase.co/functions/v1/<name>`,
  legacy JWT check off (they validate input themselves); called with the publishable key.
- Functions to deploy / keep live: `ingest`, `delete-my-data`, `my-reports`, `admin-lookup`,
  `ask-ai`, `billing`, `dtc-stats`, `email-reports`, `fleet-readonly`.
- Required secrets in Supabase -> Project Settings -> Edge Functions -> Secrets:
  - `ADMIN_KEY` (>=16 chars): unlocks `admin-lookup`
  - `READONLY_ANALYST_KEY` (>=16 chars): unlocks `fleet-readonly` (`GET` + `x-readonly-key`)
  - `RESEND_API_KEY`: enables outbound email delivery in `email-reports` and `ingest` alerts
  - `EMAIL_SIGNING_SECRET` (>=16 chars): HMAC-SHA256 signing key for verify/unsubscribe links
  - `EMAIL_FROM` (optional): sender identity (default `OBD2 Pro Link <reports@obd2prolink.com>`)
  - `EMAIL_CRON_KEY` (optional): secret header `x-cron-key` for monthly digest cron (falls back to `ADMIN_KEY`)
- Dashboard gotcha: "Deploy updates" opens a confirm dialog; without confirming, the old code stays live.
- Earlier test: End-to-end tested: consent refused without a version, VIN cut to 11,
  GPS stat dropped, bad DTC dropped, public key can't read tables, delete removes everything.

## One-time setup (for a new project)
1. Create a Supabase project (free tier), region US East.
2. SQL Editor: run both migration files in order.
3. Edge Functions: create `ingest` and `delete-my-data` from these files. They read
   `SUPABASE_URL` and `SUPABASE_SERVICE_ROLE_KEY`, which Supabase provides automatically.
4. Put the project URL and the **anon** key (public by design) in the app config.
   Never put the service role key in the app or this repo.

## Not done yet (app side)
- First-launch consent screen with a "share anonymous vehicle data" opt-in (default off),
  stored with a consent version and time.
- Random install_id (UUID) kept on the phone.
- Upload one summary per drive to `ingest`; queue offline.
- Settings: withdraw consent + "Delete my shared data" (calls `delete-my-data`).
- Privacy policy and Play Data safety updates for product-improvement analytics.
