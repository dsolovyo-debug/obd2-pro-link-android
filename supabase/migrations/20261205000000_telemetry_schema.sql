-- OBD2 Pro Link: anonymous vehicle telemetry for product improvement.
-- Privacy rules built into the schema:
--   * No names, emails, phone numbers or GPS. Emails for reports stay in the Drive logger.
--   * VINs are cut to the first 11 characters (maker, model, engine, year, plant).
--     The serial number (characters 12-17) that identifies one specific car is never stored.
--   * Every row hangs off an install_id, so "delete my data" removes everything for that install.
--   * Row Level Security is ON with no policies: the app can't read or write tables directly.
--     All writes go through the ingest Edge Function, which uses the service role.

create extension if not exists pgcrypto;

create table public.installs (
  install_id       uuid primary key,
  created_at       timestamptz not null default now(),
  last_seen_at     timestamptz not null default now(),
  app_version      text,
  platform         text,                       -- 'android'
  consent_version  text not null,              -- which consent text the user agreed to
  consented_at     timestamptz not null
);

create table public.vehicles (
  id            uuid primary key default gen_random_uuid(),
  install_id    uuid not null references public.installs(install_id) on delete cascade,
  vin_prefix    text check (vin_prefix is null or vin_prefix ~ '^[A-HJ-NPR-Z0-9]{11}$'),
  make          text,
  model         text,
  model_year    smallint check (model_year is null or model_year between 1980 and 2100),
  engine        text,
  fuel_type     text,
  obd_protocol  text,
  created_at    timestamptz not null default now(),
  unique nulls not distinct (install_id, vin_prefix)
);

create table public.drive_sessions (
  id              uuid primary key default gen_random_uuid(),
  install_id      uuid not null references public.installs(install_id) on delete cascade,
  vehicle_id      uuid references public.vehicles(id) on delete cascade,
  client_session  text not null,             -- the app's own session id, for de-duplication
  started_at      timestamptz not null,
  duration_s      integer check (duration_s is null or duration_s >= 0),
  odometer_band_k integer,                   -- odometer rounded down to 1,000 mi bands
  sample_count    integer,
  watch_mode      boolean default false,
  fault_mode      boolean default false,
  app_version     text,
  created_at      timestamptz not null default now(),
  unique (install_id, client_session)
);

-- Per-session summary for each signal (PID), e.g. coolant temp min/avg/max.
create table public.session_signal_stats (
  session_id  uuid not null references public.drive_sessions(id) on delete cascade,
  signal      text not null,                 -- e.g. 'coolantF', 'ltft', 'volts', '01_0C'
  n           integer not null,
  min_val     double precision,
  max_val     double precision,
  avg_val     double precision,
  primary key (session_id, signal)
);

-- Which PIDs / modules each vehicle answers: the core of per-model knowledge.
create table public.vehicle_supported_signals (
  vehicle_id   uuid not null references public.vehicles(id) on delete cascade,
  signal       text not null,               -- e.g. '01_0C' or 'ECU_7E8_22_F190'
  supported    boolean not null,
  last_seen_at timestamptz not null default now(),
  primary key (vehicle_id, signal)
);

create table public.dtc_events (
  id          bigserial primary key,
  session_id  uuid not null references public.drive_sessions(id) on delete cascade,
  vehicle_id  uuid references public.vehicles(id) on delete cascade,
  code        text not null check (code ~ '^[PCBU][0-9A-F]{4}$'),
  kind        text not null check (kind in ('stored','pending','permanent')),
  odometer_band_k integer,
  seen_at     timestamptz not null default now()
);

create index on public.vehicles (make, model, model_year);
create index on public.drive_sessions (vehicle_id, started_at);
create index on public.dtc_events (code);
create index on public.dtc_events (vehicle_id);

alter table public.installs                  enable row level security;
alter table public.vehicles                  enable row level security;
alter table public.drive_sessions            enable row level security;
alter table public.session_signal_stats      enable row level security;
alter table public.vehicle_supported_signals enable row level security;
alter table public.dtc_events                enable row level security;
-- No policies on purpose: anon and authenticated roles get nothing.

-- Aggregate view for building the product: per make/model/year, how common each fault code is.
create view public.dtc_by_model with (security_invoker = true) as
select v.make, v.model, v.model_year, d.code,
       count(distinct v.id) as vehicles_with_code,
       count(*)             as occurrences
from public.dtc_events d
join public.vehicles v on v.id = d.vehicle_id
group by 1, 2, 3, 4;
