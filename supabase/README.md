# Telemetry backend (Supabase)

Anonymous, opt-in vehicle data used to improve the app. Family email reports stay in the
Drive logger (`server/drive_logger.gs`); this database holds no names, emails or GPS.

## What's here
- `migrations/20261205000000_telemetry_schema.sql`: tables for installs, vehicles (VIN cut to
  11 characters), drive sessions, per-signal stats, supported signals and fault codes. RLS on,
  no public policies.
- `functions/ingest`: the only write path. Checks consent, strips identifying fields,
  rate-limits each install.
- `functions/delete-my-data`: deletes everything for one install.

## Live project (set up 2026-12-05)
- Project `obd2-telemetry` (ref `clckvuwcxfotwgmcvxfh`), org "OBD2 Pro Link", free plan.
- Functions: `https://clckvuwcxfotwgmcvxfh.supabase.co/functions/v1/ingest` and `/delete-my-data`,
  legacy JWT check off (they validate input themselves); called with the publishable key.
- All three migrations applied; functions live: ingest, delete-my-data, my-reports, admin-lookup.
- admin-lookup stays locked (503) until Dmitry sets the ADMIN_KEY secret (Edge Functions -> Secrets).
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
