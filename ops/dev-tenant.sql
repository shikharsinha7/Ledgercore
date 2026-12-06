-- ops/dev-tenant.sql: creates a tenant and its FUNDING account, for trying the API by hand on a local stack.
-- Runs as the database owner (system accounts can't be created through the API):
--   docker compose exec -T postgres psql -U ledger_owner -d ledger < ops/dev-tenant.sql
-- Temporary: the admin script (week 5) replaces it and also creates the tenant's API key.
WITH tenant AS (
  INSERT INTO tenants (name) VALUES ('dev') RETURNING id
), funding AS (
  INSERT INTO accounts (tenant_id, external_ref, currency, allow_negative)
  SELECT id, 'FUNDING', 'INR', TRUE FROM tenant
  RETURNING id, tenant_id
)
SELECT tenant_id AS tenant, id AS funding_account FROM funding;
