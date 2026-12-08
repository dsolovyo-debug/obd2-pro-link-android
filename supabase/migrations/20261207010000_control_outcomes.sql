-- Crowdsourced Vehicle Controls outcome telemetry (anonymous, opt-in).
-- Automatically records whether an experimental vehicle control command received a positive UDS
-- response or an NRC error (plus optional user Worked / Didn't work tap), so real-world runs
-- build a verified compatibility matrix without owning every car.
-- Cascades from installs(install_id) so delete-my-data removes everything cleanly.
create table public.vehicle_control_outcomes (
  id             bigserial primary key,
  install_id     uuid not null references public.installs(install_id) on delete cascade,
  vin_prefix     text check (vin_prefix is null or vin_prefix ~ '^[A-HJ-NPR-Z0-9]{11}$'),
  make           text,
  model          text,
  model_year     smallint check (model_year is null or model_year between 1980 and 2100),
  feature_id     text not null,
  ecu_header     text,
  auto_outcome   text not null check (auto_outcome in
                   ('positive', 'nrc_security', 'nrc_unsupported', 'nrc_conditions', 'no_data', 'error', 'unknown')),
  nrc_hex        text check (nrc_hex is null or nrc_hex ~ '^[0-9A-F]{2}$'),
  user_feedback  text check (user_feedback is null or user_feedback in ('worked', 'did_not_work', 'unsure')),
  app_version    text,
  created_at     timestamptz not null default now()
);

create index on public.vehicle_control_outcomes (feature_id, make, model, model_year);
create index on public.vehicle_control_outcomes (install_id, created_at desc);

alter table public.vehicle_control_outcomes enable row level security;
grant select, insert, update, delete on public.vehicle_control_outcomes to service_role;
grant usage, select on all sequences in schema public to service_role;
revoke all on public.vehicle_control_outcomes from anon, authenticated;

-- Aggregate view to see which experimental controls work on which year/make/model.
create view public.control_success_rates with (security_invoker = true) as
select
  feature_id,
  make,
  model,
  model_year,
  count(*)                                                      as total_attempts,
  count(*) filter (where auto_outcome = 'positive')             as auto_positive,
  count(*) filter (where user_feedback = 'worked')              as user_worked,
  count(*) filter (where user_feedback = 'did_not_work')        as user_failed,
  count(*) filter (where auto_outcome = 'nrc_security')         as blocked_security,
  count(*) filter (where auto_outcome = 'nrc_unsupported')      as unsupported_ecu,
  max(created_at)                                               as last_tested_at
from public.vehicle_control_outcomes
group by 1, 2, 3, 4;
revoke all on public.control_success_rates from anon, authenticated;
