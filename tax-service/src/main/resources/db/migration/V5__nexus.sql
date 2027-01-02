-- Nexus in the service (roadmap item 13).
--
-- A transaction remembers where its sale is sourced to (country and region only) and why each levy was or was not
-- collected. Committed sales, voids and refunds feed nexus_sale, which economic thresholds are tested against; a
-- sale that takes the seller over one is recorded in nexus_threshold_crossing. Both are written in the same database
-- transaction as the change that caused them. Transactions stored before this migration have no destination (the
-- engine never kept addresses), so they do not count towards thresholds.

ALTER TABLE tax_transaction
    ADD COLUMN destination_country CHAR(2),
    ADD COLUMN destination_region  TEXT;

CREATE TABLE tax_nexus_decision (
    transaction_id     UUID         NOT NULL REFERENCES tax_transaction (id),
    decision_no        INT          NOT NULL,
    country            CHAR(2)      NOT NULL,
    jurisdiction_level VARCHAR(16)  NOT NULL,
    jurisdiction_code  VARCHAR(64)  NOT NULL,
    jurisdiction_name  VARCHAR(255) NOT NULL,
    obligation         VARCHAR(24)  NOT NULL,
    PRIMARY KEY (transaction_id, decision_no),
    CONSTRAINT ck_tax_nexus_decision_obligation CHECK (
        obligation IN ('REGISTERED', 'THRESHOLD_EXCEEDED', 'NOT_REGISTERED', 'BELOW_THRESHOLD'))
);

CREATE TABLE nexus_sale (
    -- <transaction id>:<sale|void|refund-n>:<jurisdiction code>
    entry_key          TEXT        PRIMARY KEY,
    country            CHAR(2)     NOT NULL,
    jurisdiction_level VARCHAR(16) NOT NULL,
    jurisdiction_code  TEXT        NOT NULL,
    sale_date          DATE        NOT NULL,
    currency           CHAR(3)     NOT NULL,
    amount             NUMERIC     NOT NULL,
    transactions       INT         NOT NULL,
    CONSTRAINT ck_nexus_sale_transactions CHECK (transactions BETWEEN -1 AND 1)
);

CREATE INDEX ix_nexus_sale_window ON nexus_sale (country, jurisdiction_level, jurisdiction_code, sale_date);

CREATE TABLE nexus_threshold_crossing (
    id                 BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    country            CHAR(2)      NOT NULL,
    jurisdiction_level VARCHAR(16)  NOT NULL,
    jurisdiction_code  VARCHAR(64)  NOT NULL,
    jurisdiction_name  VARCHAR(255) NOT NULL,
    as_of              DATE         NOT NULL,
    transaction_id     UUID         NOT NULL REFERENCES tax_transaction (id),
    currency           CHAR(3)      NOT NULL,
    sales              NUMERIC      NOT NULL,
    transaction_count  INT          NOT NULL,
    -- The threshold as configured when it was crossed.
    threshold_sales    NUMERIC,
    threshold_count    INT,
    inclusive          BOOLEAN      NOT NULL,
    occurred_at        TIMESTAMPTZ  NOT NULL
);

-- reject_tax_document_change() is defined in V1.
CREATE TRIGGER tax_nexus_decision_append_only
    BEFORE UPDATE OR DELETE ON tax_nexus_decision
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER nexus_sale_append_only
    BEFORE UPDATE OR DELETE ON nexus_sale
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();

CREATE TRIGGER nexus_threshold_crossing_append_only
    BEFORE UPDATE OR DELETE ON nexus_threshold_crossing
    FOR EACH ROW EXECUTE FUNCTION reject_tax_document_change();
