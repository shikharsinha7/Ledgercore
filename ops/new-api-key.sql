-- ops/new-api-key.sql: one more API key for an existing tenant, for rotating keys (make the new one, switch clients
-- over, then revoke the old one with ops/revoke-api-key.sql). Runs as the database owner:
--
--   docker compose exec -T postgres psql -U ledger_owner -d ledger -v tenant=<tenant id> < ops/new-api-key.sql
--
-- Prints the key, once. See ops/new-tenant.sql for how it's made and what's stored.
WITH new_key AS (
  SELECT 'lc_' || replace(gen_random_uuid()::text, '-', '') || replace(gen_random_uuid()::text, '-', '') AS api_key
), stored AS (
  INSERT INTO api_keys (tenant_id, key_prefix, key_hash)
  SELECT CAST(:'tenant' AS uuid), left(api_key, 8), sha256(convert_to(api_key, 'UTF8')) FROM new_key
  RETURNING id
)
SELECT new_key.api_key FROM new_key, stored;
