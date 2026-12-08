-- LedgerCore  V4__webhook_endpoint_url_unique.sql
-- One endpoint per URL per tenant. POST /v1/webhook-endpoints takes no Idempotency-Key (a replay would have to store
-- and show the signing secret again), so a retried registration would otherwise create a second endpoint, and the
-- tenant would get every event twice. With this, the retry gets 409 WEBHOOK_URL_TAKEN naming the endpoint that
-- exists (DECISIONS L-D-22). The constraint's index, (tenant_id, url), also serves the consumer's lookup of a
-- tenant's endpoints.
ALTER TABLE webhook_endpoints ADD CONSTRAINT webhook_endpoints_tenant_url_uq UNIQUE (tenant_id, url);
