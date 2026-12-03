-- LedgerCore  V1__core.sql   (PostgreSQL 16; gen_random_uuid() is built in since PG13)
-- Money is always BIGINT minor units (paise, cents). No floats, no NUMERIC in the hot path.

CREATE TABLE tenants (
  id         UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  name       TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE api_keys (
  id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id  UUID  NOT NULL REFERENCES tenants(id),
  key_prefix TEXT  NOT NULL,              -- first 8 chars, safe to log
  key_hash   BYTEA NOT NULL UNIQUE,       -- SHA-256 of the full key; the key itself is shown once
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  revoked_at TIMESTAMPTZ
);

CREATE TABLE accounts (
  id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  tenant_id      UUID    NOT NULL REFERENCES tenants(id),
  external_ref   TEXT,
  currency       CHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
  allow_negative BOOLEAN NOT NULL DEFAULT FALSE,  -- TRUE only for SYSTEM accounts (funding, fees, suspense)
  balance_minor  BIGINT  NOT NULL DEFAULT 0,      -- materialised: always equals SUM(entries.amount_minor)
  held_minor     BIGINT  NOT NULL DEFAULT 0 CHECK (held_minor >= 0),
  version        BIGINT  NOT NULL DEFAULT 0,      -- bumped on every posting; doubles as the per-account entry sequence
  status         TEXT    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','FROZEN','CLOSED')),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT accounts_id_currency_uq UNIQUE (id, currency),          -- target of the composite FKs below
  CONSTRAINT accounts_tenant_ref_uq  UNIQUE (tenant_id, external_ref),
  CONSTRAINT accounts_no_overdraft   CHECK (allow_negative OR balance_minor - held_minor >= 0)
);
CREATE INDEX accounts_tenant_idx ON accounts (tenant_id);

CREATE TABLE holds (
  id             UUID PRIMARY KEY,
  tenant_id      UUID    NOT NULL REFERENCES tenants(id),
  account_id     BIGINT  NOT NULL,
  currency       CHAR(3) NOT NULL,
  amount_minor   BIGINT  NOT NULL CHECK (amount_minor > 0),
  status         TEXT    NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE','CAPTURED','VOIDED','EXPIRED')),
  captured_minor BIGINT  CHECK (captured_minor IS NULL OR (captured_minor > 0 AND captured_minor <= amount_minor)),
  expires_at     TIMESTAMPTZ NOT NULL,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  resolved_at    TIMESTAMPTZ,
  CONSTRAINT holds_account_fk FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency),
  CONSTRAINT holds_captured_consistent CHECK ((status = 'CAPTURED') = (captured_minor IS NOT NULL)),
  CONSTRAINT holds_resolved_consistent CHECK ((status = 'ACTIVE')   = (resolved_at IS NULL))
);
CREATE INDEX holds_expiry_idx         ON holds (expires_at) WHERE status = 'ACTIVE';
CREATE INDEX holds_account_active_idx ON holds (account_id) WHERE status = 'ACTIVE';

-- The journal header. Append-only: no status column, "reversed" is derived from the existence of a reversal row.
CREATE TABLE transactions (
  id                      UUID PRIMARY KEY,
  tenant_id               UUID NOT NULL REFERENCES tenants(id),
  kind                    TEXT NOT NULL CHECK (kind IN ('TRANSFER','DEPOSIT','WITHDRAWAL','HOLD_CAPTURE','REVERSAL')),
  reverses_transaction_id UUID UNIQUE REFERENCES transactions(id),   -- at most one reversal per transaction
  hold_id                 UUID UNIQUE REFERENCES holds(id),          -- a hold can be captured at most once
  description             TEXT,
  created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT reversal_has_target CHECK ((kind = 'REVERSAL') = (reverses_transaction_id IS NOT NULL))
);

-- The journal lines. Signed amounts: credit to an account is +, debit is -.
CREATE TABLE entries (
  id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  transaction_id      UUID    NOT NULL REFERENCES transactions(id),
  account_id          BIGINT  NOT NULL,
  currency            CHAR(3) NOT NULL,
  account_seq         BIGINT  NOT NULL CHECK (account_seq > 0),   -- 1,2,3... per account, gapless
  amount_minor        BIGINT  NOT NULL CHECK (amount_minor <> 0),
  balance_after_minor BIGINT  NOT NULL,
  created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT entries_account_fk        FOREIGN KEY (account_id, currency) REFERENCES accounts (id, currency),
  CONSTRAINT entries_account_seq_uq    UNIQUE (account_id, account_seq),
  CONSTRAINT entries_one_per_account   UNIQUE (transaction_id, account_id)
);
CREATE INDEX entries_tx_idx ON entries (transaction_id);

-- Idempotency: the primary key IS the ground truth. No Redis, no in-memory map.
CREATE TABLE idempotency_records (
  tenant_id       UUID NOT NULL REFERENCES tenants(id),
  idem_key        TEXT NOT NULL CHECK (length(idem_key) BETWEEN 1 AND 255),
  endpoint        TEXT NOT NULL,                 -- 'POST /v1/transfers'
  request_hash    BYTEA NOT NULL,                -- SHA-256 over method + path + canonical body
  response_status INT,
  response_body   JSONB,
  resource_id     TEXT,
  created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (tenant_id, idem_key)
);

CREATE TABLE outbox_events (
  id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  event_id       UUID  NOT NULL UNIQUE DEFAULT gen_random_uuid(),
  tenant_id      UUID  NOT NULL,
  aggregate_type TEXT  NOT NULL,
  aggregate_id   TEXT  NOT NULL,
  event_type     TEXT  NOT NULL,
  payload        JSONB NOT NULL,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  published_at   TIMESTAMPTZ
);
CREATE INDEX outbox_unpublished_idx ON outbox_events (id) WHERE published_at IS NULL;
CREATE UNIQUE INDEX outbox_one_posted_event_per_tx
  ON outbox_events (aggregate_id) WHERE event_type = 'transaction.posted';

CREATE TABLE webhook_endpoints (
  id         UUID PRIMARY KEY,
  tenant_id  UUID NOT NULL REFERENCES tenants(id),
  url        TEXT NOT NULL,
  secret     TEXT NOT NULL,              -- HMAC-SHA256 signing secret
  active     BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE processed_events (           -- consumer-side dedupe for at-least-once delivery
  consumer     TEXT NOT NULL,
  event_id     UUID NOT NULL,
  processed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (consumer, event_id)
);

CREATE TABLE webhook_deliveries (
  id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  endpoint_id      UUID  NOT NULL REFERENCES webhook_endpoints(id),
  event_id         UUID  NOT NULL,
  payload          JSONB NOT NULL,
  status           TEXT  NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','DELIVERED','DEAD')),
  attempts         INT   NOT NULL DEFAULT 0,
  next_attempt_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
  last_status_code INT,
  last_error       TEXT,
  created_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  delivered_at     TIMESTAMPTZ,
  UNIQUE (endpoint_id, event_id)
);
CREATE INDEX webhook_deliveries_due_idx ON webhook_deliveries (next_attempt_at) WHERE status = 'PENDING';

CREATE TABLE reconciliation_runs (
  id               BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  started_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at      TIMESTAMPTZ,
  status           TEXT NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING','CLEAN','DRIFT_FOUND','FAILED')),
  accounts_checked BIGINT NOT NULL DEFAULT 0,
  exceptions_found BIGINT NOT NULL DEFAULT 0
);

CREATE TABLE reconciliation_exceptions (
  id             BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  run_id         BIGINT NOT NULL REFERENCES reconciliation_runs(id),
  kind           TEXT NOT NULL CHECK (kind IN ('BALANCE_MISMATCH','HELD_MISMATCH','SEQUENCE_GAP',
                                               'VERSION_MISMATCH','CHAIN_BREAK','MISSING_OUTBOX_EVENT')),
  account_id     BIGINT,
  transaction_id UUID,
  stored_value   BIGINT,
  derived_value  BIGINT,
  detail         TEXT,
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- ===== Journal protection: append-only, balanced, at least two lines =====

CREATE FUNCTION forbid_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION '% on % is not allowed: the journal is append-only', TG_OP, TG_TABLE_NAME
    USING ERRCODE = 'integrity_constraint_violation';
END $$;

CREATE TRIGGER entries_append_only      BEFORE UPDATE OR DELETE ON entries
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER entries_no_truncate      BEFORE TRUNCATE ON entries
  FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER transactions_append_only BEFORE UPDATE OR DELETE ON transactions
  FOR EACH ROW EXECUTE FUNCTION forbid_mutation();
CREATE TRIGGER transactions_no_truncate BEFORE TRUNCATE ON transactions
  FOR EACH STATEMENT EXECUTE FUNCTION forbid_mutation();

CREATE FUNCTION assert_transaction_balanced() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE bad RECORD;
BEGIN
  SELECT currency, SUM(amount_minor) AS total INTO bad
    FROM entries WHERE transaction_id = NEW.transaction_id
    GROUP BY currency HAVING SUM(amount_minor) <> 0 LIMIT 1;
  IF FOUND THEN
    RAISE EXCEPTION 'transaction % is unbalanced in %: sum=%', NEW.transaction_id, bad.currency, bad.total
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER entries_zero_sum
  AFTER INSERT ON entries DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_transaction_balanced();

CREATE FUNCTION assert_transaction_has_lines() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  IF (SELECT count(*) FROM entries WHERE transaction_id = NEW.id) < 2 THEN
    RAISE EXCEPTION 'transaction % must have at least two entries', NEW.id
      USING ERRCODE = 'check_violation';
  END IF;
  RETURN NULL;
END $$;

CREATE CONSTRAINT TRIGGER transactions_min_lines
  AFTER INSERT ON transactions DEFERRABLE INITIALLY DEFERRED
  FOR EACH ROW EXECUTE FUNCTION assert_transaction_has_lines();
