-- "Ask AI" assistant: usage log (for per-user limits) and AI add-on entitlements.
-- Keyed by the app's random install_id only. The question text is NOT stored here;
-- only counts and token usage, so limits can be enforced and costs tracked.
create table public.ai_usage (
  id            bigserial primary key,
  install_id    uuid not null,
  created_at    timestamptz not null default now(),
  plan          text not null,                 -- 'free' or 'ai_plus' at the time of the call
  model         text,
  tokens_in     integer,
  tokens_out    integer,
  ok            boolean not null default false
);
create index on public.ai_usage (install_id, created_at desc);
create index on public.ai_usage (created_at desc);

-- Set by the billing flow later (Play subscription for the AI add-on), or by hand for family.
create table public.ai_entitlements (
  install_id  uuid primary key,
  plan        text not null default 'ai_plus' check (plan in ('ai_plus')),
  expires_at  timestamptz,                    -- null = no expiry (family / manual grant)
  source      text,                           -- 'manual', 'play'
  note        text,
  created_at  timestamptz not null default now()
);

alter table public.ai_usage        enable row level security;
alter table public.ai_entitlements enable row level security;
grant select, insert, update, delete on public.ai_usage, public.ai_entitlements to service_role;
grant usage, select on all sequences in schema public to service_role;
revoke all on public.ai_usage, public.ai_entitlements from anon, authenticated;
