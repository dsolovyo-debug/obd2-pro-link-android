-- Paid features unlocked by Google Play purchases, checked server-side with the Play Developer API.
--   pro      <- subscription "pro" (monthly/yearly) or one-time "founder_lifetime"
--   ai_plus  <- subscription "ai_addon" (also mirrored into ai_entitlements for the ask-ai limits)
create table public.purchases (
  purchase_token text primary key,
  install_id     uuid not null,
  product_id     text not null,
  kind           text not null check (kind in ('subs','inapp')),
  entitlement    text not null check (entitlement in ('pro','ai_plus')),
  state          text not null,                 -- e.g. SUBSCRIPTION_STATE_ACTIVE, PURCHASED, EXPIRED
  expires_at     timestamptz,                   -- null for lifetime
  order_id       text,
  verified_at    timestamptz not null default now(),
  raw            jsonb not null default '{}'::jsonb
);
create index on public.purchases (install_id);
create index on public.purchases (product_id);

alter table public.purchases enable row level security;
grant select, insert, update, delete on public.purchases to service_role;
revoke all on public.purchases from anon, authenticated;
