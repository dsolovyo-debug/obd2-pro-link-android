-- Per-vehicle health history (the 1k / 5k-mile milestone reports, issue manifested / resolved
-- events). Unlike the anonymous telemetry tables, these rows are a user's own report history,
-- so the odometer is stored exactly. They are still keyed only by install_id (no name/email).
-- Readable only through the my-reports function (owner) and admin-lookup (admin key).
create table public.vehicle_health_reports (
  id            bigserial primary key,
  install_id    uuid not null references public.installs(install_id) on delete cascade,
  vehicle_id    uuid not null references public.vehicles(id) on delete cascade,
  session_id    uuid references public.drive_sessions(id) on delete set null,
  kind          text not null check (kind in
                  ('baseline','milestone_1k','milestone_5k','milestone_6m','monthly','manifested','resolved')),
  bucket_tag    text,                          -- e.g. '5k_60000', prevents duplicates
  odometer_mi   integer check (odometer_mi is null or odometer_mi >= 0),
  status        text not null check (status in ('healthy','watch','attention')),
  dtcs          text[] not null default '{}',
  reasons       text[] not null default '{}',
  metrics       jsonb not null default '{}'::jsonb,
  created_at    timestamptz not null default now(),
  unique nulls not distinct (vehicle_id, kind, bucket_tag)
);
create index on public.vehicle_health_reports (vehicle_id, created_at desc);
alter table public.vehicle_health_reports enable row level security;
grant select, insert, update, delete on public.vehicle_health_reports to service_role;
grant usage, select on all sequences in schema public to service_role;
revoke all on public.vehicle_health_reports from anon, authenticated;
