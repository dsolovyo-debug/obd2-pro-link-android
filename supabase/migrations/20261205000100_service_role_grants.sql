-- The project was created with "grant API access to new tables automatically" OFF,
-- so only the server-side service role (used by the Edge Functions) gets table access.
-- anon and authenticated roles get nothing, on top of RLS.
grant usage on schema public to service_role;
grant select, insert, update, delete on all tables in schema public to service_role;
grant usage, select on all sequences in schema public to service_role;
revoke all on all tables in schema public from anon, authenticated;
