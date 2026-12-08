-- LedgerCore  V3__journal_unbalanced_exception.sql
-- Reconciliation's first check is that the journal sums to zero (per currency). V1 gave reconciliation_exceptions no
-- kind to record that finding under, so this adds one. Additive: every row V1 allowed is still allowed.
ALTER TABLE reconciliation_exceptions DROP CONSTRAINT reconciliation_exceptions_kind_check;
ALTER TABLE reconciliation_exceptions ADD CONSTRAINT reconciliation_exceptions_kind_check
  CHECK (kind IN ('JOURNAL_UNBALANCED','BALANCE_MISMATCH','HELD_MISMATCH','SEQUENCE_GAP',
                  'VERSION_MISMATCH','CHAIN_BREAK','MISSING_OUTBOX_EVENT'));
