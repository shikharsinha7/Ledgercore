-- ops/new-tenant.sql: a new tenant, its FUNDING account (the system account money enters through) and its first API
-- key. Runs as the database owner, because none of this can be done through the API:
--
--   docker compose exec -T postgres psql -U ledger_owner -d ledger -v name=acme -v currency=INR < ops/new-tenant.sql
--
-- Prints the tenant id, the funding account id and the API key. The key is shown only here: the database keeps its
-- SHA-256 and its first 8 characters, never the key. It is 'lc_' and 64 hex digits from two gen_random_uuid() calls,
-- whose randomness comes from PostgreSQL's cryptographically strong generator: 244 random bits.
WITH new_tenant AS (
  INSERT INTO tenants (name) VALUES (:'name') RETURNING id
), funding AS (
  INSERT INTO accounts (tenant_id, external_ref, currency, allow_negative)
  SELECT id, 'FUNDING', :'currency', TRUE FROM new_tenant
  RETURNING id, tenant_id
), new_key AS (
  -- volatile, so PostgreSQL computes this once and both uses below see the same key
  SELECT 'lc_' || replace(gen_random_uuid()::text, '-', '') || replace(gen_random_uuid()::text, '-', '') AS api_key
), stored AS (
  INSERT INTO api_keys (tenant_id, key_prefix, key_hash)
  SELECT new_tenant.id, left(api_key, 8), sha256(convert_to(api_key, 'UTF8')) FROM new_tenant, new_key
  RETURNING id
)
SELECT funding.tenant_id AS tenant, funding.id AS funding_account, new_key.api_key
FROM funding, new_key, stored;
