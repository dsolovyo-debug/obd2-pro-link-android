-- Automated email health reports (moved from Google Drive Apps Script to Supabase).
-- Keyed by the phone's random install_id (no foreign key to installs, so a user can opt into
-- email reports without enabling anonymous telemetry sharing, and vice versa).
-- delete-my-data deletes from this table as well as installs.
create table public.email_report_prefs (
  install_id           uuid primary key,
  email                text not null,
  owner_name           text,
  enabled              boolean not null default true,
  verified_at          timestamptz,
  last_confirm_sent_at timestamptz,
  last_test_sent_at    timestamptz,
  last_digest_sent_at  timestamptz,
  last_alert_sig       text,
  last_alert_sent_at   timestamptz,
  vehicles             jsonb not null default '[]'::jsonb,
  created_at           timestamptz not null default now(),
  updated_at           timestamptz not null default now()
);

create index on public.email_report_prefs (email);

alter table public.email_report_prefs enable row level security;
grant select, insert, update, delete on public.email_report_prefs to service_role;
revoke all on public.email_report_prefs from anon, authenticated;
