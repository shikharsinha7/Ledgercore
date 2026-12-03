-- LedgerCore  V2__roles.sql
-- The application connects as ledger_app, which cannot UPDATE or DELETE the journal even if someone drops the triggers.
-- Flyway keeps migrating as the owner role. The tests connect the app as ledger_app too, so a missing grant fails a
-- test instead of production. The password comes from the Flyway placeholder ledger_app_password (application.yml).
CREATE ROLE ledger_app LOGIN PASSWORD '${ledger_app_password}';
GRANT USAGE ON SCHEMA public TO ledger_app;

-- append-only tables: read and insert only (the journal itself, plus consumer dedupe and reconciliation findings)
GRANT SELECT, INSERT ON entries, transactions, processed_events, reconciliation_exceptions TO ledger_app;
-- tables the service updates in place (a reconciliation run is updated when it finishes)
GRANT SELECT, INSERT, UPDATE ON accounts, holds, idempotency_records, outbox_events, webhook_deliveries, reconciliation_runs TO ledger_app;
-- POST /v1/webhook-endpoints inserts a row; no endpoint of the API changes or deletes one
GRANT SELECT, INSERT ON webhook_endpoints TO ledger_app;
-- tenants and API keys are created by an admin script running as the owner, not through the API
GRANT SELECT ON tenants, api_keys TO ledger_app;
GRANT USAGE ON ALL SEQUENCES IN SCHEMA public TO ledger_app;
