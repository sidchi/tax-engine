-- Audit log and daily reconciliation (roadmap item 8).
--
-- tax_audit_event is an append-only, hash-chained record of everything that happens to a tax transaction. Rows are
-- written in the same database transaction as the change they describe, so the log can neither miss a change nor
-- record one that was rolled back. Each row carries the hash of the row before it (see AuditChain in tax-core), so
-- an edit or removal in the middle of a trail is detectable even by someone who can bypass the triggers below.
-- Transactions that existed before this migration have no trail until their next change.

CREATE TABLE tax_audit_event (
    transaction_id  UUID        NOT NULL REFERENCES tax_transaction (id),
    event_no        INT         NOT NULL,
    event_type      VARCHAR(16) NOT NULL,
    status_from     VARCHAR(20),
    status_to       VARCHAR(20) NOT NULL,
    provider_id     VARCHAR(32) NOT NULL,
    currency        CHAR(3)     NOT NULL,
    -- The tax the event concerns: the quote's total, or the amount credited by a refund.
    tax             NUMERIC     NOT NULL,
    estimated       BOOLEAN     NOT NULL,
    refund_sequence INT,
    idempotency_key VARCHAR(255),
    occurred_at     TIMESTAMPTZ NOT NULL,
    previous_hash   CHAR(64)    NOT NULL,
    hash            CHAR(64)    NOT NULL,
    PRIMARY KEY (transaction_id, event_no),
    CONSTRAINT ck_tax_audit_event_no CHECK (event_no >= 1),
    CONSTRAINT ck_tax_audit_event_type CHECK (event_type IN ('QUOTED', 'COMMITTED', 'VOIDED', 'REFUNDED')),
    CONSTRAINT ck_tax_audit_event_status_from CHECK (
        status_from IS NULL OR status_from IN ('QUOTED', 'COMMITTED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED')),
    CONSTRAINT ck_tax_audit_event_status_to
        CHECK (status_to IN ('QUOTED', 'COMMITTED', 'PARTIALLY_REFUNDED', 'REFUNDED', 'VOIDED')),
    CONSTRAINT ck_tax_audit_event_refund CHECK (
        (event_type = 'REFUNDED' AND refund_sequence IS NOT NULL AND idempotency_key IS NOT NULL)
        OR (event_type <> 'REFUNDED' AND refund_sequence IS NULL AND idempotency_key IS NULL))
);

-- reject_tax_document_change() is defined in V1; it raises for any call, so it serves every append-only table.
CREATE TRIGGER tax_audit_event_append_only
    BEFORE UPDATE OR DELETE ON tax_audit_event
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER tax_audit_event_no_truncate
    BEFORE TRUNCATE ON tax_audit_event
    FOR EACH STATEMENT EXECUTE FUNCTION reject_tax_document_change();

-- One row per reconciliation run: what was compared, when, and how it came out. Runs are never edited; running
-- again for the same provider and date adds a new run, so the history of what was known when is kept.
CREATE TABLE reconciliation_run (
    id              UUID        PRIMARY KEY,
    provider_id     VARCHAR(32) NOT NULL,
    tax_date        DATE        NOT NULL,
    generated_at    TIMESTAMPTZ NOT NULL,
    committed_count INT         NOT NULL,
    provider_count  INT         NOT NULL,
    matched_count   INT         NOT NULL,
    CONSTRAINT ck_reconciliation_run_counts CHECK (
        committed_count >= 0 AND provider_count >= 0 AND matched_count BETWEEN 0 AND committed_count)
);

CREATE INDEX ix_reconciliation_run_lookup ON reconciliation_run (provider_id, tax_date, generated_at DESC);

CREATE TABLE reconciliation_total (
    run_id        UUID    NOT NULL REFERENCES reconciliation_run (id),
    currency      CHAR(3) NOT NULL,
    committed_tax NUMERIC NOT NULL,
    provider_tax  NUMERIC NOT NULL,
    PRIMARY KEY (run_id, currency)
);

-- transaction_id is deliberately not a foreign key: a mismatch can be about a provider record the engine has never
-- heard of. Amounts are nullable for the same reason, and each side keeps its own currency because a currency
-- disagreement is itself a mismatch.
CREATE TABLE reconciliation_mismatch (
    run_id             UUID        NOT NULL REFERENCES reconciliation_run (id),
    mismatch_no        INT         NOT NULL,
    transaction_id     UUID        NOT NULL,
    kind               VARCHAR(24) NOT NULL,
    estimated          BOOLEAN     NOT NULL,
    committed_currency CHAR(3),
    committed_tax      NUMERIC,
    provider_currency  CHAR(3),
    provider_tax       NUMERIC,
    PRIMARY KEY (run_id, mismatch_no),
    CONSTRAINT ck_reconciliation_mismatch_kind CHECK (kind IN (
        'AMOUNT_DIFFERS', 'CURRENCY_DIFFERS', 'MISSING_AT_PROVIDER', 'NOT_COMMITTED_LOCALLY',
        'DUPLICATE_AT_PROVIDER')),
    CONSTRAINT ck_reconciliation_mismatch_committed CHECK ((committed_currency IS NULL) = (committed_tax IS NULL)),
    CONSTRAINT ck_reconciliation_mismatch_provider CHECK ((provider_currency IS NULL) = (provider_tax IS NULL))
);

CREATE INDEX ix_reconciliation_mismatch_transaction ON reconciliation_mismatch (transaction_id);

CREATE TRIGGER reconciliation_run_append_only
    BEFORE UPDATE OR DELETE ON reconciliation_run
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER reconciliation_total_append_only
    BEFORE UPDATE OR DELETE ON reconciliation_total
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER reconciliation_mismatch_append_only
    BEFORE UPDATE OR DELETE ON reconciliation_mismatch
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();
