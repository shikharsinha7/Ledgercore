-- ops/revoke-api-key.sql: revoke a tenant's key, named by its prefix (its first 8 characters, as logs show it). From
-- the next request on, it gets 401 like an unknown key. Runs as the database owner:
--
--   docker compose exec -T postgres psql -U ledger_owner -d ledger -v tenant=<tenant id> -v prefix=lc_1a2b3 \
--     < ops/revoke-api-key.sql
--
-- Prints how many keys it revoked: 1, or 0 if that tenant has no live key with that prefix.
WITH revoked AS (
  UPDATE api_keys SET revoked_at = now()
  WHERE tenant_id = CAST(:'tenant' AS uuid) AND key_prefix = :'prefix' AND revoked_at IS NULL
  RETURNING id
)
SELECT count(*) AS revoked FROM revoked;
